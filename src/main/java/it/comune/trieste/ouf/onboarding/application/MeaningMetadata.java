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
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Only verified Registry labels, never the text of an MCP offer or a profile heading. */
@Service
@ConditionalOnProperty(name={"ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled",
    "ouf.onboarding.row-model.meaning-metadata-enabled"},havingValue="true")
public final class MeaningMetadata {
  public static final String VIEW="MEANING_METADATA_V1";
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

  record Query(UUID practice,int revision,int ordinal,UUID analysis,String batch,JsonNode unit,String evidence) {
    static Query parseRequest(JsonNode args,boolean verification) {
      require(args.isObject() && args.size()==(verification?4:8),BAD);
      var practice=VisibilityWire.uuid(args.path("practiceRef"));
      var revision=args.path("revision");
      var ordinal=args.path("ordinal");
      require(revision.isInt() && revision.intValue()>0 && ordinal.isInt()
          && ordinal.intValue()>=0 && ordinal.intValue()<512,BAD);
      if(verification) {
        var hash=args.path("evidenceHash");
        require(hash.isTextual() && hash.asText().matches("sha256:[0-9a-f]{64}"),BAD);
        return new Query(practice,revision.intValue(),ordinal.intValue(),null,null,null,hash.asText());
      }
      var unit=args.path("unitProfileRef");
      require(RowV2.is(args) && VIEW.equals(args.path("view").textValue())
          && "table:0".equals(SourceUnitProfiles.Reference.parse(unit).unitRef()),BAD);
      // The opening binds the MCP batch by its digest, not by a UUID.
      var batch=args.path("batchId");
      require(batch.isTextual() && batch.asText().matches("[a-f0-9]{64}"),BAD);
      return new Query(practice,revision.intValue(),ordinal.intValue(),VisibilityWire.uuid(args.path("analysisId")),
          batch.asText(),unit,null);
    }

    void matches(int current,UUID analysisId,String batchId,JsonNode profile) {
      if(revision!=current || evidence==null && (!analysis.equals(analysisId)
          || !batch.equals(batchId) || !unit.equals(profile))) throw RowModelArchive.stale();
    }

    ObjectNode checked(ObjectNode result) {
      if(evidence!=null && !evidence.equals(result.path("evidenceHash").textValue())) throw RowModelArchive.stale();
      return result;
    }
  }

  public ObjectNode read(PrincipalContext actor,JsonNode args,boolean verification) {
    var query=Query.parseRequest(args,verification);
    return query.checked(csv.meaningMetadata(actor,query,this));
  }

  // This method is called only after the direct HUMAN review checked the exact
  // published revisions. The immutable challenge binds the owner and configuration.
  public void remember(PrincipalContext actor,UUID challenge,ObjectNode card) {
    if(actor.actorType()!=PrincipalContext.ActorType.HUMAN || actor.servicePrincipalId()!=null || !actor.scopes().contains(RowModelService.REVIEW))
      throw new SecurityException();
    var model=card.path("rowModel");
    if(!RowV2.is(model) || !RowV2.columnPolicy(model) || !"COMPLETE".equals(card.path("termVerification").asText())) return;
    var labels=labels(model,card.path("verifiedTerms"));
    if(labels.isEmpty()) return;
    db.sql("""
        insert into ouf_onboarding.csv_meaning_metadata(challenge_id,profile_hash,labels)
        select w.challenge_id,:profile,cast(:labels as jsonb)
        from ouf_onboarding.csv_review w join ouf_onboarding.csv_practice p using(practice_id)
        join ouf_onboarding.approval_challenge q on q.challenge_id=w.challenge_id
        where w.challenge_id=:id and p.tenant_id=:tenant and p.subject_id=:subject and p.issuer=:issuer
          and q.configuration_hash=:config and w.revision=:revision and q.status='CREATED'
          and q.expires_at>clock_timestamp() and p.column_access_enabled
        on conflict do nothing
        """).param("id",challenge).param("profile",hash(model.required("source")))
        .param("labels",canonical(labels)).param("tenant",actor.tenantId()).param("issuer",actor.issuer())
        .param("subject",actor.subjectId()).param("config",card.required("configuration_hash").textValue())
        .param("revision",model.required("revision").intValue()).update();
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

  private static String normalize(String label) {
    var value=Normalizer.normalize(label,Normalizer.Form.NFC);
    if(value.length()<2 || value.length()>32 || !WORD.matcher(value).matches()
        || value.split("_").length>3) return null;
    return value;
  }

  private static String comparable(String term) {
    return Normalizer.normalize(term,Normalizer.Form.NFKC).toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
  }

  private static String fold(String value) {
    var compatible=Normalizer.normalize(value,Normalizer.Form.NFKD).toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
    return MARKS.matcher(compatible).replaceAll("");
  }

  private static boolean matches(Set<String> words,String cell) {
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

  static ObjectNode document(JsonNode pin,JsonNode model,JsonNode config,JsonNode labels,int ordinal,
                             boolean human,Supplier<byte[]> bytes) {
    var source=model.required("source");
    var tenant=pin.path("tenant").asText("");
    require(!tenant.isBlank() && tenant.length()<=256 && tenant.chars().noneMatch(Character::isISOControl),BAD);
    require(pin.path("sourceId").asText().matches("csv-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"),BAD);
    VisibilityWire.uuid(pin.path("assetId"));
    VisibilityWire.uuid(pin.path("practiceRef"));
    require("table:0".equals(SourceUnitProfiles.Reference.parse(pin.path("unitProfileRef")).unitRef()),BAD);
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
