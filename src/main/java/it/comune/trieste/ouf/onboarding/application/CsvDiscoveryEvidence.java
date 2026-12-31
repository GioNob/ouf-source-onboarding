package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowModelArchive.stale;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Append-only decisions. A verifier may only re-read the last committed generation. */
record CsvDiscoveryEvidence(JdbcClient db) {
  static final String CONTRACT="MeaningMetadataV2";
  static final String POLICY="CSV_DISCOVERY_POLICY_V2";

  private record Wait(UUID id,long failures,long seconds) {}

  private static DomainFailure waiting(long seconds) {
    return new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"CSV_SERVICE_WAIT","CSV_SERVICE_WAIT",
        Map.of("retryAfter",Math.max(1,seconds),"retryable",true));
  }

  /** D-155. MCP owns polling. After a temporary failure only one authorized read may probe
   * the same dependency. No transaction or delegation survives the wait. */
  <T> T guard(String tenant,String dependency,Supplier<T> read) {
    var wait=db.sql("""
        select incident_id,failures,ceil(extract(epoch from retry_at-clock_timestamp()))::bigint
        from ouf_onboarding.csv_discovery_wait where tenant_id=:t and dependency=:d and resolved_at is null
        """).param("t",tenant).param("d",dependency)
        .query((r,i)->new Wait(r.getObject(1,UUID.class),r.getLong(2),r.getLong(3))).optional().orElse(null);
    UUID fence=UUID.randomUUID();
    if(wait!=null) {
      if(wait.seconds()>0) throw waiting(wait.seconds());
      if(db.sql("""
          update ouf_onboarding.csv_discovery_wait set fence=:f,retry_at=clock_timestamp()+interval '35 seconds'
          where incident_id=:id and resolved_at is null and retry_at<=clock_timestamp()
          """).param("f",fence).param("id",wait.id()).update()!=1) throw waiting(5);
    }
    T value;
    try {
      value=read.get();
      CsvResponseTime.check();
    } catch(RuntimeException failure) {
      var delay=RowCsvPractice.retryDelay(failure);
      if(delay==null && !RowRetry.interruptedTransport(failure)) throw failure;
      long seconds=Math.max(RowRetry.seconds(wait==null?0:(int)Math.min(wait.failures(),127)),
          delay==null?0:delay.toSeconds()+(delay.getNano()>0?1:0));
      if(wait==null) db.sql("""
          insert into ouf_onboarding.csv_discovery_wait as w(incident_id,tenant_id,dependency,retry_at,failures)
          values(:id,:t,:d,clock_timestamp()+:s*interval '1 second',1)
          on conflict (tenant_id,dependency) where resolved_at is null do update
          set retry_at=greatest(w.retry_at,excluded.retry_at) where w.fence is null
          """).param("id",fence).param("t",tenant).param("d",dependency).param("s",seconds).update();
      else db.sql("""
          update ouf_onboarding.csv_discovery_wait set failures=failures+1,fence=null,
            retry_at=clock_timestamp()+:s*interval '1 second'
          where incident_id=:id and fence=:f and resolved_at is null
          """).param("s",seconds).param("id",wait.id()).param("f",fence).update();
      throw waiting(seconds);
    }
    if(wait!=null && db.sql("""
        update ouf_onboarding.csv_discovery_wait set resolved_at=clock_timestamp(),fence=null
        where incident_id=:id and fence=:f and resolved_at is null and retry_at>clock_timestamp()
        """).param("id",wait.id()).param("f",fence).update()!=1) throw stale();
    return value;
  }

  record Scope(UUID practice,UUID challenge,int revision,int ordinal,String configuration,String profile,
               UUID publication,UUID classRevision,ObjectNode projection) {
    static Scope of(JsonNode pin,JsonNode model,JsonNode terms,UUID challenge,int ordinal,String configuration) {
      var root=model.at("/plan/roots/record").asText();
      var binding=RowModel.index(terms.required("semanticReferenceBindings"),"semanticId").get(root);
      if(binding==null || !"CLASS".equals(binding.path("artifactType").textValue())
          || !pin.at("/catalog/publicationSetId").equals(binding.get("publicationSetId"))) throw stale();
      var out=JSON.createObjectNode();
      for(var key:List.of("tenant","sourceId","practiceRef","assetId")) out.set(key,pin.required(key));
      out.set("unitProfileRef",JSON.valueToTree(SourceUnitProfiles.chatTable(model.get("source")).asMap()));
      return new Scope(VisibilityWire.uuid(pin.get("practiceRef")),challenge,model.required("revision").intValue(),
          ordinal,configuration,pin.required("profileHash").textValue(),VisibilityWire.uuid(binding.path("publicationSetId")),
          VisibilityWire.uuid(binding.path("revisionId")),out);
    }
    String tenant() { return projection.required("tenant").textValue(); }
  }

  static ObjectNode document(JsonNode projection,int revision,int ordinal,UUID operation,int generation,
                             CsvDiscoveryClassification decision) {
    if(decision.state()!=CsvDiscoveryClassification.State.ALLOWED) return decision.response();
    MeaningMetadata.validateProjection(projection);
    var out=JSON.createObjectNode().put("contract",CONTRACT).put("state","ALLOWED");
    for(String key:List.of("tenant","sourceId","practiceRef","assetId","unitProfileRef")) out.set(key,projection.required(key));
    out.put("revision",revision).put("ordinal",ordinal).put("operationId",operation.toString())
        .put("classificationGeneration",generation).put("policyVersion",POLICY).put("lexiconVersion",decision.version())
        .put("field",decision.field());
    out.set("meaningTerms",JSON.valueToTree(decision.entry().meaning()));
    out.set("classTerms",JSON.valueToTree(decision.entry().classes()));
    return out.put("evidenceHash",hash(out));
  }

  CsvDiscoveryLexicon lexicon(String tenant,UUID publication,UUID revision,boolean lock) {
    return db.sql("""
        select lexicon_version,manifest::text,not revoked and expires_at>clock_timestamp() active
        from ouf_onboarding.csv_discovery_lexicon
        where tenant_id=:t and publication_set_id=:p and class_revision=:r
        order by lexicon_version desc limit 1
        """+(lock?" for share":"")).param("t",tenant).param("p",publication).param("r",revision)
        .query((r,i)->r.getBoolean(3)?CsvDiscoveryLexicon.parse(r.getString(1),parseFile(r.getString(2))):null)
        .optional().orElse(null);
  }

  private UUID confirmed(Scope scope,CsvDiscoveryLexicon lexicon) {
    if(lexicon==null) return null;
    return db.sql("""
        select entry_id from ouf_onboarding.csv_discovery_meaning_command
        where challenge_id=:c and ordinal=:o and lexicon_version=:v
        """).param("c",scope.challenge()).param("o",scope.ordinal()).param("v",lexicon.version())
        .query(UUID.class).optional().orElse(null);
  }

  ObjectNode replay(PrincipalContext actor,CsvDiscoveryEligibility.Command cmd) {
    if(cmd==null) return null;
    return db.sql("""
        select request_hash,generation from ouf_onboarding.csv_discovery_meaning_command
        where tenant_id=:t and issuer=:i and subject_id=:s and command_key=:k
        """).param("t",actor.tenantId()).param("i",actor.issuer()).param("s",actor.subjectId()).param("k",cmd.key())
        .query((r,i)->{
          RowCsvAccess.sameIntent(cmd.digest(),r.getString(1));
          return cmd.recorded(r.getInt(2));
        }).optional().orElse(null);
  }

  record Inputs(CsvDiscoveryLexicon lexicon,UUID confirmed,String label,String scan) {}

  Inputs inputs(Scope scope,JsonNode model,JsonNode terms,CsvDiscoveryEligibility.Command command,boolean lock) {
    var lexicon=lexicon(scope.tenant(),scope.publication(),scope.classRevision(),lock);
    var selected=confirmed(scope,lexicon);
    if(command!=null) {
      if(lexicon==null || !lexicon.version().equals(command.version()) || lock && selected!=null) throw stale();
      selected=command.entry();
    }
    String label=null;
    if(selected==null && lexicon!=null) {
      String name=model.at("/source/projection/header").path(scope.ordinal()).asText();
      var leaf=RowModel.index(model.at("/plan/leaves"),"field").get(name);
      if(leaf==null) throw stale();
      String iri=leaf.at("/target/propertyIri").asText();
      var binding=RowModel.index(terms.required("semanticReferenceBindings"),"semanticId").get(iri);
      var rule=lexicon.rules().get(name);
      if(rule!=null && rule.automatic()==null && binding!=null && "PROPERTY".equals(binding.path("artifactType").textValue())
          && scope.publication().toString().equals(binding.path("publicationSetId").textValue())) {
        var labels=db.sql("""
            select labels::text from ouf_onboarding.csv_meaning_metadata where challenge_id=:c and profile_hash=:h
            """).param("c",scope.challenge()).param("h",scope.profile()).query(String.class)
            .optional().map(RowJson::parseFile).orElseGet(JSON::createObjectNode);
        if(binding.required("revisionId").equals(labels.path(iri).get("revisionId")))
          label=labels.path(iri).path("term").textValue();
      }
    }
    var key=JSON.createArrayNode().add(POLICY).add(scope.profile()).add(scope.configuration())
        .add(scope.ordinal()).add(lexicon==null?null:lexicon.version()).add(lexicon==null?null:lexicon.digest())
        .add(Objects.toString(selected,"")).add(label);
    return new Inputs(lexicon,selected,label,hash(key));
  }

  CsvDiscoveryEligibility.Progress progress(Scope scope,String scan) {
    return new CsvDiscoveryEligibility.Progress() {
      public int completed() {
        return db.sql("""
            select completed from ouf_onboarding.csv_discovery_scan
            where practice_id=:p and ordinal=:o and scan_hash=:h
            """).param("p",scope.practice()).param("o",scope.ordinal()).param("h",scan)
            .query(Integer.class).optional().orElse(0);
      }
      public void save(int rows) {
        CsvResponseTime.check();
        db.sql("""
            insert into ouf_onboarding.csv_discovery_scan as s(practice_id,ordinal,scan_hash,completed)
            values(:p,:o,:h,:n) on conflict (practice_id,ordinal,scan_hash)
            do update set completed=excluded.completed where s.completed<excluded.completed
            """).param("p",scope.practice()).param("o",scope.ordinal()).param("h",scan).param("n",rows).update();
      }
    };
  }

  private record Prior(int generation,String digest,UUID operation,String evidence) {}

  // Called with the native practice and challenge locked after repeating the authorization checks.
  ObjectNode record(PrincipalContext actor,Scope scope,Inputs inputs,CsvDiscoveryClassification decision,
                    CsvDiscoveryEligibility.Command cmd,boolean verification) {
    boolean allowed=decision.state()==CsvDiscoveryClassification.State.ALLOWED;
    if(cmd!=null && !allowed) throw new SecurityException();
    var previous=db.sql("""
        select generation,decision_hash,operation_id,evidence_hash from ouf_onboarding.csv_discovery_eligibility
        where practice_id=:p and ordinal=:o order by generation desc limit 1
        """).param("p",scope.practice()).param("o",scope.ordinal())
        .query((r,i)->new Prior(r.getInt(1),r.getString(2),r.getObject(3,UUID.class),r.getString(4)))
        .optional().orElse(new Prior(0,null,null,null));
    UUID entry=allowed?decision.entry().id():null;
    var digest=hash(JSON.createArrayNode().add(inputs.scan()).add(scope.challenge().toString()).add(scope.revision())
        .add(decision.state().name()).add(decision.reason()).add(Objects.toString(entry,"")).add(decision.field()));
    boolean same=digest.equals(previous.digest());
    if(verification && (!same || !allowed)) throw stale();
    int generation=same?previous.generation():Math.incrementExact(previous.generation());
    UUID operation=same?previous.operation():allowed?UUID.randomUUID():null;
    var out=document(scope.projection(),scope.revision(),scope.ordinal(),operation,generation,decision);
    if(same) {
      if(!Objects.equals(previous.evidence(),out.path("evidenceHash").textValue())) throw stale();
      if(allowed && db.sql("""
          select exists(select from ouf_onboarding.csv_discovery_offer
            where operation_id=:op and state='CANCELLED')
          """).param("op",operation).query(Boolean.class).single()) {
        if(verification) throw stale();
        return JSON.createObjectNode().put("contract",CONTRACT).put("state","LOCAL_ONLY")
            .put("reasonCode","DISCOVERY_NOT_AUTHORIZED");
      }
      return out;
    }
    var lexicon=inputs.lexicon();
    CsvResponseTime.check();
    db.sql("""
        insert into ouf_onboarding.csv_discovery_eligibility(practice_id,ordinal,generation,revision,challenge_id,
          profile_hash,policy_version,lexicon_version,lexicon_hash,entry_id,scan_hash,decision_hash,state,reason,
          operation_id,evidence_hash)
        values(:p,:o,:g,:r,:c,:profile,:policy,:v,:lex,:entry,:scan,:digest,:state,:reason,:op,:evidence)
        """).param("p",scope.practice()).param("o",scope.ordinal()).param("g",generation).param("r",scope.revision())
        .param("c",scope.challenge()).param("profile",scope.profile()).param("policy",POLICY)
        .param("v",lexicon==null?null:lexicon.version()).param("lex",lexicon==null?null:lexicon.digest())
        .param("entry",entry).param("scan",inputs.scan()).param("digest",digest).param("state",decision.state().name())
        .param("reason",decision.reason()).param("op",operation).param("evidence",out.path("evidenceHash").textValue()).update();
    if(cmd==null) return out;
    if(db.sql("""
        insert into ouf_onboarding.csv_discovery_meaning_command(tenant_id,issuer,subject_id,command_key,request_hash,
          challenge_id,practice_id,ordinal,generation,lexicon_version,entry_id)
        values(:t,:i,:s,:k,:h,:c,:p,:o,:g,:v,:entry) on conflict do nothing
        """).param("t",actor.tenantId()).param("i",actor.issuer()).param("s",actor.subjectId())
        .param("k",cmd.key()).param("h",cmd.digest()).param("c",cmd.challenge()).param("p",scope.practice())
        .param("o",cmd.ordinal()).param("g",generation).param("v",cmd.version()).param("entry",cmd.entry()).update()!=1)
      throw SourceApiConversation.conflict("IDEMPOTENCY_KEY_REUSE");
    return cmd.recorded(generation);
  }
}
