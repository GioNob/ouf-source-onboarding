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

  static DomainFailure waiting(long seconds) {
    return new DomainFailure(HttpStatus.SERVICE_UNAVAILABLE,"CSV_SERVICE_WAIT","CSV_SERVICE_WAIT",
        Map.of("retryAfter",Math.max(1,seconds),"retryable",true));
  }

  /** D-155. MCP owns polling. After a temporary failure only one authorized read may probe
   * the same dependency. No transaction or delegation survives the wait. */
  <T> T guard(String tenant,String dependency,Supplier<T> read) {
    return guard(tenant,dependency,null,read);
  }

  <T> T proof(String tenant,UUID operation,Supplier<T> read) {
    return guard(tenant,"DISCOVERY_PROOF:"+operation,"DISCOVERY_PROOF",read);
  }

  // An HTTP wait can mean that just this proof is incomplete. Share the
  // circuit only for a transport failure without an owner response.
  static boolean offline(RuntimeException failure) {
    return failure instanceof SourceApiFetchPort.Failure f && f.transientFailure() && f.httpStatus()==0
        || failure instanceof RowDelivery.Transient t && t.status==0
        || RowRetry.interruptedTransport(failure);
  }

  private Wait due(String tenant,String dependency) {
    var wait=db.sql("""
        select incident_id,failures,ceil(extract(epoch from retry_at-clock_timestamp()))::bigint
        from ouf_onboarding.csv_discovery_wait where tenant_id=:t and dependency=:d and resolved_at is null
        """).param("t",tenant).param("d",dependency)
        .query((r,i)->new Wait(r.getObject(1,UUID.class),r.getLong(2),r.getLong(3))).optional().orElse(null);
    if(wait!=null && wait.seconds()>0) throw waiting(wait.seconds());
    return wait;
  }

  private void reserve(Wait wait,UUID fence) {
    if(wait!=null) {
      if(db.sql("""
          update ouf_onboarding.csv_discovery_wait set fence=:f,retry_at=clock_timestamp()+interval '35 seconds'
          where incident_id=:id and resolved_at is null and retry_at<=clock_timestamp()
          """).param("f",fence).param("id",wait.id()).update()!=1) throw waiting(5);
    }
  }

  private <T> T guard(String tenant,String dependency,String transport,Supplier<T> read) {
    var wait=due(tenant,dependency);
    var shared=transport==null?null:due(tenant,transport);
    UUID fence=UUID.randomUUID();
    reserve(wait,fence);
    reserve(shared,fence);
    T value;
    try {
      value=read.get();
      CsvResponseTime.check();
    } catch(RuntimeException failure) {
      var delay=RowCsvPractice.retryDelay(failure);
      if(delay==null && failure instanceof DomainFailure f && RowRetry.temporary(f.status().value())) {
        var hint=f.properties().getOrDefault("retryAfter",f.properties().get("retryAfterSeconds"));
        delay=java.time.Duration.ofSeconds(hint instanceof Number n?Math.max(0,n.longValue()):0);
      }
      if(delay==null && !RowRetry.interruptedTransport(failure)) {
        if(transport!=null && failure instanceof DomainFailure f && f.status()==HttpStatus.CONFLICT) {
          resolved(wait,fence);
          resolved(shared,fence);
        }
        throw failure;
      }
      if(transport!=null && offline(failure)) {
        dependency=transport;
        wait=shared;
      } else resolved(shared,fence);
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
    resolved(wait,fence);
    resolved(shared,fence);
    return value;
  }

  private void resolved(Wait wait,UUID fence) {
    if(wait!=null && db.sql("""
        update ouf_onboarding.csv_discovery_wait set resolved_at=clock_timestamp(),fence=null
        where incident_id=:id and fence=:f and resolved_at is null and retry_at>clock_timestamp()
        """).param("id",wait.id()).param("f",fence).update()!=1) throw stale();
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

  CsvDiscoveryLexicon lexicon(String tenant,UUID publication,UUID revision,UUID challenge,JsonNode catalog,boolean lock) {
    record Receipt(String manifest,java.time.LocalDate date) {}
    var receipt=db.sql("""
        select c.manifest,(c.recorded_at at time zone 'UTC')::date
        from ouf_onboarding.csv_review w join ouf_onboarding.csv_receipt c using(practice_id,revision)
        join ouf_onboarding.approval_challenge q on q.challenge_id=w.challenge_id
        where w.tenant_id=:t and w.challenge_id=:c and q.status='CREATED' and q.expires_at>clock_timestamp()
        """).param("t",tenant).param("c",challenge)
        .query((r,i)->new Receipt(r.getString(1),r.getObject(2,java.time.LocalDate.class))).optional();
    if(receipt.isEmpty()) return null;
    var manifest=parseFile(receipt.get().manifest());
    String digest=hash(manifest);
    if(!publication.toString().equals(manifest.path("publicationSetId").textValue())
        || !digest.equals(catalog.path("hash").textValue()) || !manifest.path("version").equals(catalog.get("version")))
      throw stale();
    if(!lock) db.sql("""
        insert into ouf_onboarding.csv_discovery_publication(tenant_id,publication_set_id,catalog_hash,lexicon_version)
        values(:t,:p,:h,:v) on conflict do nothing
        """).param("t",tenant).param("p",publication).param("h",digest).param("v",receipt.get().date()).update();
    var date=db.sql("""
        select to_char(lexicon_version,'YYYY-MM-DD') from ouf_onboarding.csv_discovery_publication
        where tenant_id=:t and publication_set_id=:p and catalog_hash=:h and not revoked
        """+(lock?" for share":"")).param("t",tenant).param("p",publication).param("h",digest)
        .query(String.class).optional();
    if(date.isEmpty()) return null;
    record Rules(String version,String manifest,boolean active) {}
    var rules=db.sql("""
        select lexicon_version,manifest::text,not revoked and expires_at>clock_timestamp() active
        from ouf_onboarding.csv_discovery_lexicon
        where tenant_id=:t and publication_set_id=:p and class_revision=:r
        order by lexicon_version desc limit 1
        """+(lock?" for share":"")).param("t",tenant).param("p",publication).param("r",revision)
        .query((r,i)->new Rules(r.getString(1),r.getString(2),r.getBoolean(3)))
        .optional().orElse(null);
    if(rules!=null && !rules.active()) return null;
    var overlay=rules==null?null:CsvDiscoveryLexicon.parse(rules.version(),parseFile(rules.manifest()));
    var labels=db.sql("""
        select array(select jsonb_array_elements_text(discovery_labels))
        from ouf_onboarding.csv_meaning_metadata where challenge_id=:c
        """).param("c",challenge).query((r,i)->Arrays.asList((String[])r.getArray(1).getArray())).optional().orElse(null);
    return CsvDiscoveryLexicon.published(overlay==null?date.get():overlay.version(),digest,
        manifest.path("turtle").asText(),overlay,labels);
  }

  // A renewed card may reuse a choice, never the old authority. Only the continuous
  // expiry chain qualifies. A later cancellation or revocation also covers renewals.
  record Confirmation(int ordinal,UUID entry,String scan) {
    boolean matches(String profile,String configuration,CsvDiscoveryLexicon lexicon) {
      return scan.equals(scanHash(profile,configuration,ordinal,lexicon,entry,null));
    }
  }

  List<Confirmation> confirmations(UUID practice,int revision,UUID challenge,int ordinal,String version) {
    return db.sql(CsvReviewRenewal.CHAIN+"""
        select m.ordinal,m.entry_id,e.scan_hash
        from chain h join ouf_onboarding.csv_discovery_meaning_command m on m.challenge_id=h.challenge_id
        join ouf_onboarding.csv_discovery_eligibility e on e.practice_id=m.practice_id
          and e.ordinal=m.ordinal and e.generation=m.generation
        where m.practice_id=:p and (:o<0 or m.ordinal=:o) and m.lexicon_version=:lex
          and not exists (select 1 from ouf_onboarding.csv_discovery_meaning_command later
            where later.practice_id=m.practice_id and later.ordinal=m.ordinal and later.generation>m.generation)
          and (m.challenge_id=:c or not exists (
            select 1 from ouf_onboarding.csv_discovery_eligibility n
            where n.practice_id=m.practice_id and n.ordinal=m.ordinal and n.generation>=m.generation
              and (n.state in ('DENIED_PERSONAL','DENIED_RESTRICTED')
                or exists (select 1 from ouf_onboarding.csv_discovery_offer o
                  where o.operation_id=n.operation_id and o.state in ('CANCELLED','DISMISSED','BLOCKED'))
                or exists (select 1 from ouf_onboarding.csv_discovery_end x
                  where x.operation_id=n.operation_id and x.state='REVOKED'))))
        """).param("p",practice).param("r",revision).param("c",challenge).param("v",null,java.sql.Types.INTEGER)
        .param("o",ordinal).param("lex",version)
        .query((r,i)->new Confirmation(r.getInt(1),UUID.fromString(r.getString(2)),r.getString(3))).list();
  }

  private UUID confirmed(Scope scope,CsvDiscoveryLexicon lexicon) {
    if(lexicon==null) return null;
    return confirmations(scope.practice(),scope.revision(),scope.challenge(),scope.ordinal(),lexicon.version())
        .stream().filter(c->c.matches(scope.profile(),scope.configuration(),lexicon))
        .map(Confirmation::entry).findFirst().orElse(null);
  }

  static String visibility(String configuration,JsonNode choice) {
    if(choice==null || choice.isNull()) return configuration;
    ObjectNode selection=choice.deepCopy();
    selection.remove("ordinal");
    return hash(JSON.createArrayNode().add(configuration).add(selection));
  }

  private static String scanHash(String profile,String configuration,int ordinal,CsvDiscoveryLexicon lexicon,
                                 UUID selected,String label) {
    return hash(JSON.createArrayNode().add(POLICY).add(profile).add(configuration)
        .add(ordinal).add(lexicon==null?null:lexicon.version()).add(lexicon==null?null:lexicon.digest())
        .add(Objects.toString(selected,"")).add(label));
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
    var lexicon=lexicon(scope.tenant(),scope.publication(),scope.classRevision(),scope.challenge(),model.path("catalog"),lock);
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
    return new Inputs(lexicon,selected,label,scanHash(scope.profile(),scope.configuration(),scope.ordinal(),
        lexicon,selected,label));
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

  String terminal(UUID operation) {
    return db.sql("select state from ouf_onboarding.csv_discovery_end where operation_id=:op")
        .param("op",operation).query(String.class).optional().orElse(null);
  }

  String finish(UUID operation,String state) {
    db.sql("""
        insert into ouf_onboarding.csv_discovery_end(operation_id,state) values(:op,:s)
        on conflict do nothing
        """).param("op",operation).param("s",state).update();
    return terminal(operation);
  }

  // Re-evaluate the exact source and preview grants under the active policy. Never use a
  // caller-supplied owner or retain the short-lived Gateway proof as a credential.
  record Access(PrincipalContext owner,MeaningMetadata.Query query) {}

  Access access(MeaningMetadata.Authority request) {
    return db.sql("""
        select p.subject_id,p.issuer,a.workload,a.audience,a.acr,array(select jsonb_array_elements_text(a.roles)),e.practice_id,e.revision,e.ordinal
        from ouf_onboarding.csv_discovery_eligibility e
        join ouf_onboarding.csv_discovery_access a using(operation_id)
        join ouf_onboarding.csv_practice p using(practice_id)
        where p.tenant_id=:t and e.operation_id=:op and e.generation=:g and e.evidence_hash=:h
          and e.state='ALLOWED' and e.policy_version=:policy
          and not exists(select from ouf_onboarding.csv_discovery_eligibility n
            where n.practice_id=e.practice_id and n.ordinal=e.ordinal and n.generation>e.generation)
        """).param("t",request.tenant()).param("op",request.operation()).param("g",request.generation())
        .param("h",request.evidence()).param("policy",POLICY).query((r,i)->{
          var roles=Set.of((String[])r.getArray(6).getArray());
          var owner=new PrincipalContext(r.getString(1),request.tenant(),PrincipalContext.ActorType.HUMAN,
              r.getString(3),r.getString(5),r.getString(2),r.getString(4),
              Set.of(ManagedOnboardingReviewService.READ,"ouf.managed-source.preview"),
              new PrincipalContext.IdentityClaims(roles,r.getString(5),Set.of(),null));
          var query=new MeaningMetadata.Query(r.getObject(7,UUID.class),r.getInt(8),r.getInt(9),null,null,null,
              request.evidence(),true,request.operation(),request.generation());
          return new Access(owner,query);
        }).optional().orElse(null);
  }

  private void rememberAccess(PrincipalContext actor,UUID operation) {
    if(operation==null || actor.servicePrincipalId()==null) return;
    db.sql("""
        insert into ouf_onboarding.csv_discovery_access(operation_id,workload,audience,acr,roles)
        values(:op,:w,:aud,:acr,cast(:roles as jsonb)) on conflict do nothing
        """).param("op",operation).param("w",actor.servicePrincipalId()).param("aud",actor.audience())
        .param("acr",actor.authenticationContextRef())
        .param("roles",canonical(JSON.valueToTree(actor.claims()==null?Set.of():actor.claims().externalRoleRefs()))).update();
  }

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
    boolean same=digest.equals(previous.digest())
        && (previous.operation()==null || terminal(previous.operation())==null);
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
      if(!verification) rememberAccess(actor,operation);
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
    if(cmd==null) {
      rememberAccess(actor,operation);
      return out;
    }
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
