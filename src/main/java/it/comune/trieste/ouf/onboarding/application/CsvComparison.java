package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.function.BiConsumer;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import org.springframework.http.HttpStatus;

/** Private messages. Only counts and redacted differences are useful to a reviewer. */
final class CsvComparison {
  static final RowSchema SCHEMA=RowSchema.CsvVersion.V1;
  static final int PAGE=1<<20;
  private static final String PLACEHOLDER=new UUID(0,0).toString();
  private static final String HASH="sha256:"+"0".repeat(64);
  final ObjectNode start;
  final CsvVersionRows rows;

  private CsvComparison(ObjectNode start,CsvVersionRows rows) {
    this.start=start;
    this.rows=rows;
  }

  /** Freeze a checked source model and a server-owned plan before any UDP request. */
  static CsvComparison freeze(JsonNode create,JsonNode model,byte[] file,RowCsvChoices choices,JsonNode plan,
                              CsvIdentityPlan.Base base,UUID practice,String type,String partition,boolean confirm) {
    SCHEMA.part("create",create);
    CsvIdentityPlan.check(model,plan);
    var source=model.required("source");
    var destination=create.required("destination");
    var binding=RowModel.binding(model);
    require(binding.equals(model.at("/result/binding")) && "PASS".equals(model.at("/result/status").asText())
        && (create.required("unitProfileRef").equals(source.get("unitProfileRef"))
            || SourceUnitProfiles.chatTable(source).equals(SourceUnitProfiles.Reference.parse(create.get("unitProfileRef"))))
        && SourceApiSchemaV2.fingerprint(source.required("schemaVersion").asText(),source.required("projection"))
            .equals(source.required("schemaHash").asText()),"ROW_EXECUTION_PINS");
    var frozen=RowCsv.freeze(model,file,choices);
    var rows=new CsvVersionRows(model,frozen,plan,base==null?null:base.start().required("identityPlan"));
    require(rows.counts.get("represented").intValue()>0,"CSV_ALL_ROWS_QUARANTINED");
    require(rows.minimal,RowCsvRows.REDUNDANT);
    var start=JSON.createObjectNode().put("contract","ouf.csv-version.v1")
        .put("tenant",model.required("tenant").asText()).put("sourceId",source.required("sourceId").asText())
        .put("practiceRef",practice.toString()).put("typeCode",type).put("partitionKey",partition)
        .put("requestHash",hash(create)).put("choicesHash",hash(choices.json()))
        .put("identityPlanHash",hash(plan)).put("confirmUncertainCessations",confirm)
        .put("rows",rows.outcomes.size()).put("rowHashesHash",hash(frozen.asset().get("rowHashes")))
        .put("rowGroupsHash",hash(rows.outcomes));
    start.setAll(binding);
    start.set("revision",model.required("revision"));
    start.set("identityPlan",plan.deepCopy());
    start.set("unitProfileRef",source.get("unitProfileRef"));
    start.set("fileHash",source.at("/observed/fileHash"));
    start.set("destination",destination.deepCopy());
    require((base!=null)=="REPLACE".equals(destination.path("mode").asText()),"CSV_BASE_CHANGED");
    if(base!=null) {
      for(String field:List.of("tenant","sourceId","typeCode","partitionKey"))
        require(start.get(field).equals(base.start().get(field)),"CSV_BASE_CHANGED");
      start.set("continuity",base.continuity(destination));
      start.set("baseSequenceNo",base.outcome().requiredAt("/lot/sequenceNo"));
      start.set("baseOutcomeHash",base.outcome().required("outcomeHash"));
      start.put("baseGenerationRef",base.generationRef());
    } else require(plan.get("correspondences").isEmpty(),"CSV_RENAME");
    check("start",start,MAX_BYTES);
    return new CsvComparison(start,rows);
  }

  /** After current-head verification, an unchanged intent returns CURRENT without reserving another comparison. */
  Optional<ObjectNode> unchanged(CsvIdentityPlan.Base base,JsonNode priorCreate,JsonNode priorReview,
                                 JsonNode create,JsonNode review) {
    if(!start.has("continuity")) return Optional.empty();
    require(base.continuity(start.get("destination")).equals(start.get("continuity"))
        && base.generationRef().equals(start.path("baseGenerationRef").asText())
        && hash(priorCreate).equals(base.start().path("requestHash").asText())
        && hash(create).equals(start.path("requestHash").asText()),"CSV_BASE_CHANGED");
    for(var pair:List.of(Map.entry(base.start(),priorReview),Map.entry((JsonNode)start,review))) {
      require(pair.getKey().required("rowGroupsHash").equals(pair.getValue().at("/rows/outcome"))
          && pair.getKey().required("choicesHash").asText().equals(hash(pair.getValue().requiredAt("/rows/choices"))),
          "CSV_DRIFT");
    }
    if(!intent(priorCreate,base.start(),priorReview).equals(intent(create,start,review))) return Optional.empty();
    var current=JSON.createObjectNode().put("state","CURRENT").put("sourceId",start.get("sourceId").asText())
        .put("practiceRef",base.start().get("practiceRef").asText())
        .put("publicationRef",base.outcome().at("/lot/scope/bundleRef").asText());
    current.set("sequenceNo",base.outcome().at("/lot/sequenceNo"));
    SCHEMA.part("current",current);
    return Optional.of(current);
  }

  /** Compare only after authority and current head verification, without transport or deposit identifiers. */
  static String intent(JsonNode create,JsonNode start,JsonNode review) {
    var options=JSON.createObjectNode();
    for(String key:List.of("readerProofsContract","extensions","sourceCurrent","confirmedDateField"))
      if(create.has(key)) options.set(key,create.get(key));
    ObjectNode plan=start.required("identityPlan").deepCopy();
    plan.remove("correspondences");
    var parts=JSON.createArrayNode().add(options);
    for(String key:List.of("tenant","sourceId","fileHash","planHash")) parts.add(start.required(key));
    return hash(parts.add(plan).add(review.required("rows")).add(review.required("open"))
        .add(start.required("confirmUncertainCessations")));
  }

  /** What the person approves of this comparison. The confirmation of a completely different list is asked on the card. */
  static ObjectNode version(JsonNode start,JsonNode result) {
    var counts=result.required("counts");
    boolean replace=start.has("continuity");
    var out=JSON.createObjectNode().put("mode",replace?"REPLACE":"NEW");
    for(String field:List.of("comparisonRef","comparisonHash")) out.set(field,result.required(field));
    for(String field:List.of("identityPlan","identityPlanHash","confirmUncertainCessations")) out.set(field,start.required(field));
    var confirmed=out.putObject("confirmedCounts");
    for(String field:List.of("new","recognized","returned","ceased","kept","heldRows")) confirmed.set(field,counts.required(field));
    if(replace) {
      for(String field:List.of("sourceId","basePracticeRef","basePublicationRef")) out.set(field,start.get("destination").required(field));
      for(String field:List.of("baseSequenceNo","baseOutcomeHash","baseGenerationRef")) out.set(field,start.required(field));
      out.set("visibilityBase",result.required("visibilityBase"));
      out.put("confirmReplacement",different(counts));
    }
    SCHEMA.part("version",out);
    return out;
  }

  /** Nothing of the published list is in the new one. */
  static boolean different(JsonNode counts) {
    return counts.required("recognized").intValue()==0 && counts.required("ceased").intValue()>0;
  }

  /** The asset of a version names the lists of the rows by their digest: UDP already has them. */
  static ObjectNode asset(JsonNode start,Manifest manifest,JsonNode version) {
    var out=JSON.createObjectNode().put("groupCount",manifest.count()).put("groupsHash",manifest.hash());
    for(String field:List.of("fileHash","unitProfileRef","rows","rowHashesHash","rowGroupsHash")) out.set(field,start.required(field));
    out.set("version",version);
    SCHEMA.part("asset",out);
    return out;
  }

  /** Whether the file read now is the one of the asset. The rows held for their linked objects are only in the lists of UDP. */
  static boolean sameFile(JsonNode asset,JsonNode frozen) {
    return !asset.has("version")?asset.equals(frozen):asset.get("fileHash").equals(frozen.get("fileHash"))
        && asset.get("unitProfileRef").equals(frozen.get("unitProfileRef"))
        && asset.get("rows").intValue()==frozen.required("rowHashes").size()
        && asset.get("rowHashesHash").asText().equals(hash(frozen.get("rowHashes")));
  }

  static void check(String kind,JsonNode body,int max) {
    if(size(body)>max) throw tooLarge();
    SCHEMA.part(kind,body);
  }

  private static DomainFailure tooLarge() {
    return new DomainFailure(HttpStatus.PAYLOAD_TOO_LARGE,"UDP_LOT_TOO_LARGE","UDP_LOT_TOO_LARGE");
  }

  record Manifest(int count,String hash,JsonNode counts) {
    ObjectNode finish(String ref) {
      return JSON.createObjectNode().put("comparisonRef",ref).put("groupCount",count).put("groupsHash",hash);
    }
  }

  Manifest groups(BiConsumer<Integer,ObjectNode> save) { return groups(rows,save); }

  private static ObjectNode envelope(int number,int first,int last,ArrayNode items,String hash) {
    var group=JSON.createObjectNode().put("comparisonRef",PLACEHOLDER).put("groupNo",number)
        .put("firstRow",first).put("lastRow",last).put("itemsHash",hash);
    group.set("items",items);
    return group;
  }

  static boolean fits(int row,ObjectNode item) {
    return size(envelope(row+1,row,row,JSON.createArrayNode().add(item),HASH))<=PAGE;
  }

  /** Stream the canonical manifest. UUID and digest lengths are fixed, even before start. */
  static Manifest groups(CsvVersionRows rows,BiConsumer<Integer,ObjectNode> save) {
    MessageDigest digest;
    try { digest=MessageDigest.getInstance("SHA-256"); }
    catch(NoSuchAlgorithmException missing) { throw new IllegalStateException(missing); }
    digest.update((byte)'[');
    int number=0,first=0;
    while(first<rows.outcomes.size()) {
      var items=JSON.createArrayNode();
      long bytes=size(envelope(++number,first,first,items,HASH))-Integer.toString(first).length();
      for(int row=first;row<rows.outcomes.size() && items.size()<1000;row++) {
        var item=rows.item(row);
        bytes+=size(item)+(items.isEmpty()?0:1);
        if(bytes+Integer.toString(row).length()>PAGE) break;
        items.add(item);
      }
      if(items.isEmpty()) throw tooLarge();
      String itemsHash=hash(items);
      var group=envelope(number,first,first+items.size()-1,items,itemsHash);
      check("group",group,PAGE);
      save.accept(number,group);
      var pair=JSON.createObjectNode().put("groupNo",number).put("itemsHash",itemsHash);
      if(number>1) digest.update((byte)',');
      digest.update(canonical(pair).getBytes(StandardCharsets.UTF_8));
      first+=items.size();
    }
    digest.update((byte)']');
    return new Manifest(number,"sha256:"+HexFormat.of().formatHex(digest.digest()),rows.counts);
  }

  static ObjectNode withRef(ObjectNode group,String ref) {
    require(hash(group.get("items")).equals(group.get("itemsHash").asText()),"CSV_GROUP_CONFLICT");
    return group.put("comparisonRef",ref);
  }

  static void verifyResult(JsonNode start,Manifest manifest,JsonNode result) {
    check("result",result,MAX_BYTES);
    var counts=result.required("counts");
    manifest.counts().properties().forEach(e->require(e.getValue().equals(counts.get(e.getKey())),"CSV_COUNTS"));
    require(counts.get("new").asLong()+counts.get("recognized").asLong()==counts.get("represented").asLong()
        && counts.get("returned").asLong()<=counts.get("recognized").asLong()
        && result.get("uncertain").asLong()<=counts.get(start.get("confirmUncertainCessations").asBoolean()?"ceased":"kept").asLong()
        && start.has("continuity")==result.hasNonNull("visibilityBase"),"CSV_COUNTS");
    var pin=JSON.createObjectNode().put("groupsHash",manifest.hash());
    pin.set("start",start);
    for(String key:List.of("comparisonRef","counts","effectsHash","visibilityBase","uncertain","openedAt","expiresAt"))
      pin.set(key,result.required(key));
    require(hash(pin).equals(result.get("comparisonHash").asText()),"CSV_COMPARISON");
  }

  static ObjectNode differences(JsonNode result,int offset,int limit) {
    var query=JSON.createObjectNode().put("comparisonRef",result.required("comparisonRef").asText())
        .put("comparisonHash",result.required("comparisonHash").asText()).put("offset",offset).put("limit",limit);
    SCHEMA.part("differences",query);
    return query;
  }

  static void verifyPage(JsonNode query,JsonNode page,JsonNode result) {
    check("page",page,PAGE);
    for(String field:List.of("comparisonRef","comparisonHash","offset"))
      require(query.required(field).equals(page.get(field)),"CSV_COMPARISON");
    int n=page.get("items").size();
    long next=query.get("offset").asLong()+n;
    var counts=result.required("counts");
    long total=counts.get("represented").asLong()+counts.get("kept").asLong()+counts.get("ceased").asLong();
    require((n>0 || next==total) && n<=query.get("limit").asInt() && next<=total
        && (next==total?page.get("nextOffset").isNull():page.get("nextOffset").asLong()==next),"CSV_REF");
    for(var effect:page.get("items")) {
      String action=effect.get("action").asText();
      boolean absent=Set.of("KEPT","CEASED").contains(action);
      require(absent==effect.get("ordinal").isNull()
          && (absent || effect.get("ordinal").asLong()<counts.get("rows").asLong())
          && action.equals("NEW")==effect.get("previous").isNull()
          && (!effect.get("uncertain").asBoolean() || absent),"CSV_COMPARISON");
    }
  }
}
