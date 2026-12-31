package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.io.*;
import java.text.Normalizer;
import java.util.*;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Verified Registry labels in V1 and owner-approved lexical entries in V2. */
@Service
@ConditionalOnProperty(name={"ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled",
    "ouf.onboarding.row-model.meaning-metadata-enabled"},havingValue="true")
public final class MeaningMetadata {
  public static final String VIEW="MEANING_METADATA_V1";
  public static final String VIEW_V2="MEANING_METADATA_V2";
  @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.row-model.discovery-v2-enabled:false}")
  private boolean discoveryEnabled;
  public static final String VERIFY="ouf.onboarding.meaning-metadata.verify";
  private static final String CONTRACT="MeaningMetadataV1";
  private static final String BAD="SEM_DISCOVERY_ARGUMENTS_INVALID";
  private static final Pattern WORD=Pattern.compile("\\p{L}+(?:_\\p{L}+)*");
  private static final Pattern LETTERS=Pattern.compile("\\p{L}+");
  private static final Pattern MARKS=Pattern.compile("\\p{M}+");
  private final JdbcClient db;
  private final RowCsvPractice csv;

  MeaningMetadata(JdbcClient db,RowCsvPractice csv) {
    this.db=db;
    this.csv=csv;
  }

  public boolean discoveryEnabled() { return discoveryEnabled; }

  record Authority(String tenant,UUID operation,int generation,String evidence) {
    private static final String TYPE="MeaningAuthorityV1";

    static Authority parseRequest(JsonNode args) {
      var tenant=args.path("tenantId").asText("");
      var generation=args.path("classificationGeneration");
      var evidence=args.path("evidenceHash");
      require(args.isObject() && args.size()==5 && TYPE.equals(args.path("contract").textValue())
          && args.path("tenantId").isTextual() && !tenant.isBlank() && tenant.length()<=256
          && tenant.chars().noneMatch(Character::isISOControl) && generation.isInt() && generation.intValue()>0
          && evidence.isTextual() && evidence.asText().matches("sha256:[0-9a-f]{64}"),BAD);
      return new Authority(tenant,VisibilityWire.uuid(args.path("operationId")),generation.intValue(),evidence.asText());
    }

    ObjectNode response(String state) {
      return JSON.createObjectNode().put("contract",TYPE).put("operationId",operation.toString())
          .put("classificationGeneration",generation).put("evidenceHash",evidence).put("state",state);
    }
  }

  public ObjectNode current(PrincipalContext service,JsonNode args) {
    if(!discoveryEnabled || service.actorType()!=PrincipalContext.ActorType.SERVICE
        || !service.scopes().equals(Set.of(VERIFY))) throw new SecurityException();
    var request=Authority.parseRequest(args);
    if(!service.tenantId().equals(request.tenant())) throw new SecurityException();
    var evidence=new CsvDiscoveryEvidence(db);
    var access=evidence.access(request);
    if(access==null) return request.response("STALE");
    String end=evidence.terminal(request.operation());
    if(end!=null) return request.response(end);
    try {
      var query=access.query();
      var result=csv.current(access,evidence);
      if("WAIT_CLASSIFICATION".equals(result.path("state").textValue())) throw CsvDiscoveryEvidence.waiting(15);
      query.checked(result);
      return request.response("CURRENT");
    } catch(SecurityException revoked) {
      return request.response(evidence.finish(request.operation(),"REVOKED"));
    } catch(DomainFailure failure) {
      if("ROW_STALE_VERSION".equals(failure.code())) return request.response(evidence.finish(request.operation(),"STALE"));
      if(failure.status().value()==403) return request.response(evidence.finish(request.operation(),"REVOKED"));
      throw failure;
    }
  }

  record Query(UUID practice,int revision,int ordinal,UUID analysis,String batch,JsonNode unit,String evidence,
               boolean discovery,UUID operation,int generation) {
    static Query parseRequest(JsonNode args,boolean verification) {
      boolean v2=verification?args.has("contract"):VIEW_V2.equals(args.path("view").textValue());
      require(args.isObject() && args.size()==(verification?(v2?7:4):8),BAD);
      var practice=VisibilityWire.uuid(args.path("practiceRef"));
      var revision=args.path("revision");
      var ordinal=args.path("ordinal");
      require(revision.isInt() && revision.intValue()>0 && ordinal.isInt()
          && ordinal.intValue()>=0 && ordinal.intValue()<512,BAD);
      if(verification) {
        var hash=args.path("evidenceHash");
        require(hash.isTextual() && hash.asText().matches("sha256:[0-9a-f]{64}"),BAD);
        var generation=args.path("classificationGeneration");
        require(!v2 || "MeaningEvidenceV2".equals(args.path("contract").textValue())
            && generation.isInt() && generation.intValue()>0,BAD);
        return new Query(practice,revision.intValue(),ordinal.intValue(),null,null,null,hash.asText(),
            v2,v2?VisibilityWire.uuid(args.path("operationId")):null,generation.asInt());
      }
      var unit=args.path("unitProfileRef");
      require(RowV2.is(args) && (v2 || VIEW.equals(args.path("view").textValue()))
          && "table:0".equals(SourceUnitProfiles.Reference.parse(unit).unitRef()),BAD);
      // The opening binds the MCP batch by its digest, not by a UUID.
      var batch=args.path("batchId");
      require(batch.isTextual() && batch.asText().matches("[a-f0-9]{64}"),BAD);
      return new Query(practice,revision.intValue(),ordinal.intValue(),VisibilityWire.uuid(args.path("analysisId")),
          batch.asText(),unit,null,v2,null,0);
    }

    void matches(int current,UUID analysisId,String batchId,JsonNode profile) {
      if(revision!=current || evidence==null && (!analysis.equals(analysisId)
          || !batch.equals(batchId) || !unit.equals(profile))) throw RowModelArchive.stale();
    }

    ObjectNode checked(ObjectNode result) {
      if(evidence!=null && (!evidence.equals(result.path("evidenceHash").textValue()) || discovery &&
          (!operation.toString().equals(result.path("operationId").textValue())
              || generation!=result.path("classificationGeneration").asInt()
              || !evidence.equals(hash(result.deepCopy().without("evidenceHash")))))) throw RowModelArchive.stale();
      return result;
    }
  }

  public ObjectNode read(PrincipalContext actor,JsonNode args,boolean verification) {
    var query=Query.parseRequest(args,verification);
    if(query.discovery()) {
      if(!discoveryEnabled) throw new SecurityException();
      return query.checked(csv.discovery(actor,query,null,new CsvDiscoveryEvidence(db)));
    }
    return query.checked(csv.meaningMetadata(actor,query,this));
  }

  public ObjectNode confirm(PrincipalContext actor,UUID challenge,byte[] body) {
    if(!discoveryEnabled || actor.actorType()!=PrincipalContext.ActorType.HUMAN || actor.servicePrincipalId()!=null)
      throw new SecurityException();
    var command=CsvDiscoveryEligibility.parseCommand(body);
    require(challenge.equals(command.challenge()),BAD);
    return csv.discovery(actor,null,command,new CsvDiscoveryEvidence(db));
  }

  // This method is called only after the direct HUMAN review checked the exact
  // published revisions. The immutable challenge binds the owner and configuration.
  public void remember(PrincipalContext actor,UUID challenge,ObjectNode card) {
    remember(actor,challenge,card,Set.of());
  }

  public void remember(PrincipalContext actor,UUID challenge,ObjectNode card,Set<String> published) {
    if(actor.actorType()!=PrincipalContext.ActorType.HUMAN || actor.servicePrincipalId()!=null || !actor.scopes().contains(RowModelService.REVIEW))
      throw new SecurityException();
    var model=card.path("rowModel");
    if(!RowV2.is(model) || !RowV2.columnPolicy(model) || !"COMPLETE".equals(card.path("termVerification").asText())) return;
    var labels=labels(model,card.path("verifiedTerms"));
    if(discoveryEnabled && card.has("meaningReview")) {
      for(var leaf:model.at("/plan/leaves")) if(RowV2.openable(leaf) && "PROPERTY".equals(leaf.at("/target/role").textValue()))
        add(labels,card.path("verifiedTerms"),leaf.at("/target/propertyIri").asText(),"PROPERTY");
    }
    if(labels.isEmpty() && published.isEmpty() && !(discoveryEnabled && card.has("meaningReview"))) return;
    db.sql("""
        insert into ouf_onboarding.csv_meaning_metadata(challenge_id,profile_hash,labels,discovery_labels)
        select w.challenge_id,:profile,cast(:labels as jsonb),cast(:published as jsonb)
        from ouf_onboarding.csv_review w join ouf_onboarding.csv_practice p using(practice_id)
        join ouf_onboarding.approval_challenge q on q.challenge_id=w.challenge_id
        where w.challenge_id=:id and p.tenant_id=:tenant and p.subject_id=:subject and p.issuer=:issuer
          and q.configuration_hash=:config and w.revision=:revision and q.status='CREATED'
          and q.expires_at>clock_timestamp() and p.column_access_enabled
        on conflict do nothing
        """).param("id",challenge).param("profile",hash(model.required("source")))
        .param("published",canonical(JSON.valueToTree(published))).param("labels",canonical(labels)).param("tenant",actor.tenantId()).param("issuer",actor.issuer())
        .param("subject",actor.subjectId()).param("config",card.required("configuration_hash").textValue())
        .param("revision",model.required("revision").intValue()).update();
  }

  /** Optional, local-only choices. Never amend the review, its fingerprint or its selection. */
  public void discoveryChoices(PrincipalContext actor,UUID challenge,ObjectNode card) {
    if(!discoveryEnabled || !card.has("meaningReview") || !challenge.toString().equals(card.path("challenge_id").asText())
        || !"COMPLETE".equals(card.path("termVerification").asText())) return;
    if(actor.actorType()!=PrincipalContext.ActorType.HUMAN || actor.servicePrincipalId()!=null
        || !actor.scopes().contains(RowModelService.REVIEW)) throw new SecurityException();
    try {
      var model=card.path("rowModel");
      var root=card.path("verifiedTerms").path(model.at("/plan/roots/record").asText());
      if(!"CLASS".equals(root.path("artifactType").textValue())) return;
      var evidence=new CsvDiscoveryEvidence(db);
      var lexicon=evidence.lexicon(actor.tenantId(),VisibilityWire.uuid(model.at("/catalog/publicationSetId")),
          VisibilityWire.uuid(root.path("revisionId")),challenge,model.path("catalog"),false);
      if(lexicon==null) return;
      var local=JSON.createObjectNode();
      var choices=lexicon.choices(card.at("/meaningReview/columns"),card.path("personalWarnings"),local);
      // Do not invite another confirmation during the gap before MCP posts its first update.
      if(!choices.path("columns").isEmpty() && card.hasNonNull("onboarding_version_id")) {
        var practice=VisibilityWire.uuid(card.get("onboarding_version_id"));
        var profile=hash(model.required("source"));
        var confirmed=new HashSet<Integer>();
        for(var c:evidence.confirmations(practice,model.required("revision").asInt(),challenge,-1,lexicon.version())) {
          var column=card.at("/meaningReview/columns").path(c.ordinal());
          var configuration=CsvDiscoveryEvidence.visibility(card.required("configuration_hash").textValue(),column.get("choice"));
          if(c.matches(profile,configuration,lexicon)) confirmed.add(c.ordinal());
        }
        var rows=choices.withArray("columns");
        for(int i=rows.size()-1;i>=0;i--) if(confirmed.contains(rows.get(i).get("ordinal").asInt())) rows.remove(i);
      }
      if(!local.isEmpty()) card.set("discoveryLocalReasons",local);
      if(!choices.path("columns").isEmpty()) card.set("discoveryLexicon",choices);
    } catch(IllegalArgumentException | org.springframework.dao.DataAccessException | DomainFailure unavailable) {
      // The separate discovery channel reports the fault. The ordinary review stays usable.
      card.remove("discoveryLexicon");
    }
  }

  static ObjectNode labels(JsonNode model,JsonNode verified) {
    var result=JSON.createObjectNode();
    for(var leaf:model.at("/plan/leaves")) if(allowed(leaf))
      add(result,verified,leaf.at("/target/propertyIri").asText(),"PROPERTY");
    if(!result.isEmpty()) add(result,verified,model.at("/plan/roots/record").asText(),"CLASS");
    return result;
  }

  private static void add(ObjectNode labels,JsonNode verified,String iri,String kind) {
    var term=verified.path(iri);
    if(!kind.equals(term.path("artifactType").textValue())) return;
    var entry=labels.putObject(iri);
    entry.set("revisionId",term.required("revisionId"));
    var label=normalize(term.path("labelIt").asText(""));
    if(label!=null && !fold(label).equals(fold(term.path("descriptionIt").asText(""))))
      entry.put("term",label);
  }

  private static boolean allowed(JsonNode leaf) {
    return RowV2.CSV_POLICY.equals(leaf.path("policyRef").textValue())
        && "OPEN".equals(leaf.path("dataAccessLabel").textValue())
        && RowV2.OPEN_REASON.equals(leaf.path("accessReason").textValue()) && RowV2.openable(leaf)
        && !RowLocalKey.technical(leaf) && !"IDENTITY".equals(leaf.at("/target/role").textValue())
        && !RowV2.LIST_IDENTIFIER.equals(leaf.at("/target/propertyIri").textValue());
  }

  static ObjectNode local(String reason) {
    return JSON.createObjectNode().put("contract",CONTRACT).put("state","LOCAL_ONLY").put("reasonCode",reason);
  }

  static String normalize(String label) {
    var value=Normalizer.normalize(label,Normalizer.Form.NFC);
    if(value.length()<2 || value.length()>32 || !WORD.matcher(value).matches()
        || value.split("_").length>3) return null;
    return value;
  }

  private static String comparable(String term) {
    return Normalizer.normalize(term,Normalizer.Form.NFKC).toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
  }

  static String fold(String value) {
    var compatible=Normalizer.normalize(value,Normalizer.Form.NFKD).toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
    return MARKS.matcher(compatible).replaceAll("");
  }

  static boolean matches(Set<String> words,String cell) {
    if(cell.isEmpty()) return false;
    var value=fold(cell);
    if(words.contains(value)) return true;
    var parts=LETTERS.matcher(value);
    while(parts.find()) if(words.contains(parts.group())) return true;
    return false;
  }

  private static boolean unsafe(JsonNode source,byte[] bytes,List<String> terms) {
    if(!RowCsv.digest(bytes).equals(source.at("/observed/fileHash").textValue())) throw RowModelArchive.stale();
    var words=new HashSet<String>();
    for(String term:terms) {
      var folded=fold(term);
      words.add(folded);
      words.add(folded.replace("_",""));
      Collections.addAll(words,folded.split("_"));
    }
    try(var parser=new CsvRecords(CsvFormatAdapter.decode(bytes),RowCsv.format(source.required("projection")))) {
      for(var row:parser) {
        CsvResponseTime.check();
        for(String cell:row) if(matches(words,cell)) return true;
      }
    } catch(IOException | UncheckedIOException invalid) {
      throw RowModelArchive.stale();
    }
    return false;
  }

  ObjectNode project(JsonNode pin,JsonNode model,UUID challenge,JsonNode config,int ordinal,
                     CsvMeaningHistory.Snapshot choice,Supplier<byte[]> bytes) {
    boolean human=false;
    if(choice!=null) for(var selected:choice.choices()) {
      if(selected.path("ordinal").asInt(-1)!=ordinal) continue;
      if(!selected.path("open").asBoolean()) return local("COLUMN_RESTRICTED");
      human="SELECT".equals(selected.path("action").textValue());
    }
    var labels=db.sql("""
        select labels::text from ouf_onboarding.csv_meaning_metadata
        where challenge_id=:c and profile_hash=:h
        """).param("c",challenge).param("h",pin.required("profileHash").textValue())
        .query(String.class).optional().map(RowJson::parseFile).orElseGet(JSON::createObjectNode);
    // The delegate sees the chat schema. The original source hash stays private.
    var projected=JSON.createObjectNode();
    for(var key:List.of("tenant","sourceId","practiceRef","assetId")) projected.set(key,pin.required(key));
    projected.set("unitProfileRef",JSON.valueToTree(SourceUnitProfiles.chatTable(model.get("source")).asMap()));
    return document(projected,model,config,labels,ordinal,human,bytes);
  }

  static void validateProjection(JsonNode pin) {
    var tenant=pin.path("tenant").asText("");
    require(!tenant.isBlank() && tenant.length()<=256 && tenant.chars().noneMatch(Character::isISOControl),BAD);
    require(pin.path("sourceId").asText().matches("csv-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"),BAD);
    VisibilityWire.uuid(pin.path("assetId"));
    VisibilityWire.uuid(pin.path("practiceRef"));
    require("table:0".equals(SourceUnitProfiles.Reference.parse(pin.path("unitProfileRef")).unitRef()),BAD);
  }

  static ObjectNode document(JsonNode pin,JsonNode model,JsonNode config,JsonNode labels,int ordinal,
                             boolean human,Supplier<byte[]> bytes) {
    var source=model.required("source");
    validateProjection(pin);
    var name=source.at("/projection/header").path(ordinal);
    if(!name.isTextual()) throw RowModelArchive.stale();
    var leaf=RowModel.index(model.at("/plan/leaves"),"field").get(name.textValue());
    if(leaf==null || !leaf.hasNonNull("dataAccessLabel")) return local("PROFILE_CLASSIFICATION_PENDING");
    if(!allowed(leaf)) return local("COLUMN_RESTRICTED");
    var property=leaf.at("/target/propertyIri").asText();
    var root=model.at("/plan/roots/record").asText();
    var bindings=RowModel.index(config.path("semanticReferenceBindings"),"semanticId");
    if(!labels.has(property)) return local("NO_VERIFIED_MEANING");
    for(String iri:List.of(property,root)) if(labels.has(iri)) {
      var binding=bindings.get(iri);
      if(binding==null || !binding.required("revisionId").equals(labels.path(iri).get("revisionId"))
          || !binding.required("publicationSetId").equals(model.at("/catalog/publicationSetId"))
          || !(iri.equals(property)?"PROPERTY":"CLASS").equals(binding.path("artifactType").textValue()))
        throw RowModelArchive.stale();
    }
    var term=labels.path(property).path("term").textValue();
    var type=labels.path(root).path("term").textValue();
    if(term==null || !term.equals(normalize(term)) || type!=null && !type.equals(normalize(type)))
      return local("UNSAFE_MEANING_TERMS");
    if(type!=null && comparable(type).equals(comparable(term))) type=null;
    var terms=type==null?List.of(term):List.of(term,type);
    if(terms.stream().mapToInt(String::length).sum()>48 || unsafe(source,bytes.get(),terms))
      return local("UNSAFE_MEANING_TERMS");
    var out=JSON.createObjectNode().put("contract",CONTRACT);
    for(var key:List.of("tenant","sourceId","practiceRef","assetId","unitProfileRef")) out.set(key,pin.required(key));
    out.set("revision",model.required("revision"));
    out.put("ordinal",ordinal).put("field",human?"APPROVED_COLUMN_TERM":"COLUMN_MEANING_LABEL")
        .put("classField",type==null?null:"ROW_CLASS_LABEL");
    out.putArray("meaningTerms").add(term);
    var classes=out.putArray("classTerms");
    if(type!=null) classes.add(type);
    return out.put("evidenceHash",hash(out));
  }
}
