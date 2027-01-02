package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;
import static it.comune.trieste.ouf.onboarding.application.RowCsvTermPlan.*;
import static it.comune.trieste.ouf.onboarding.application.RowCsvTermPlan.State.*;
import java.util.function.Consumer;

/** At most one Semantic mutation per advance. A pending command survives a lost reply or process. */
public final class RowCsvTermCommands {
  private RowCsvTermCommands() {}

  /** Stable request bytes even after PostgreSQL jsonb has reordered the members. */
  public static byte[] payload(ObjectNode request) {
    return canonical(request).getBytes(java.nio.charset.StandardCharsets.UTF_8);
  }
  public interface Gateway {
    int SEARCH_LIMIT=100;
    JsonNode command(String operation,String key,ObjectNode body);
    JsonNode card(String batch);
    JsonNode decide(String batch,ObjectNode body);
    JsonNode published(List<String> revisions);
    JsonNode search(String query,String domain);
  }
  public static final class Refusal extends RuntimeException {
    public final String reason;
    public final Duration delay;
    public final ObjectNode details;
    public Refusal(String reason,Duration delay) {
      this(reason,delay,JSON.createObjectNode());
    }
    public Refusal(String reason,Duration delay,ObjectNode details) {
      super(reason);
      this.details=details;
      this.reason=reason;
      this.delay=delay;
    }
  }
  static final String INTEGRITY="CSV_TERM_INTEGRITY", EXPIRED="SEM_REVIEW_BATCH_STALE_CARD";

  static void decide(ObjectNode p,ObjectNode input) {
    fields(input,"contract","requestId","expectedVersion","expectedContentHash","decision","comment","refresh");
    require(state(p)==READY && p.has("hash") && p.get("hash").equals(input.get("expectedContentHash")),CHANGED);
    var choice=input.path("decision").asText();
    require(Set.of("APPROVED","REJECTED","CHANGES_REQUESTED").contains(choice),INVALID);
    var approving="APPROVED".equals(choice);
    var reason=approving?"":text(input.path("comment"),500);
    require(!approving || !input.has("comment") && input.path("refresh").isBoolean() && input.get("refresh").booleanValue(),INVALID);
    var letters=reason.replaceAll("(?U)\\s","");
    require(approving || letters.codePointCount(0,letters.length())>=10,INVALID);
    var payload=JSON.createObjectNode().put("expectedContentHash",p.get("hash").asText());
    var items=payload.putArray("items");
    for(var item:p.get("items")) {
      var decision=items.addObject().put("position",item.required("position").intValue())
          .put("revisionId",uuid(item.path("revisionId"))).put("decision",choice);
      if(!approving) decision.put("comment",reason);
    }
    require(reason.getBytes(java.nio.charset.StandardCharsets.UTF_8).length*items.size()<=32768 && size(payload)<=61440,LIMIT);
    p.put("choice",choice).set("decision",payload);
    move(p,PUBLISHING);
  }

  private static String key(ObjectNode p,JsonNode item,String suffix) {
    return "csv1:"+p.get("planId").textValue()+":"+item.path("itemId").asText(p.get("planId").textValue())+":"+suffix;
  }

  // Proposal reads carry an immutable result and a separate, live root observation.
  // Batch reads are themselves observations and have no result envelope.
  private record Reply(JsonNode result,JsonNode observed) {}

  private static Reply send(ObjectNode p,Gateway remote,Consumer<ObjectNode> save,String op,String key,ObjectNode body) {
    if(p.has("pending")) {
      var pending=p.get("pending");
      require(key.equals(pending.path("key").asText()) && op.equals(pending.path("operation").asText())
          && canonical(body).equals(canonical(pending.required("body"))),INTEGRITY);
      try {
        var receipt=read(remote,key,op);
        return new Reply("review".equals(op)?receipt:receipt.required("result"),receipt);
      } catch(Refusal failure) {
        if(!"PROPOSAL_RECEIPT_NOT_FOUND".equals(failure.reason)) throw failure;
        if(pending.path("received").asBoolean()) throw new Refusal("WAITING",Duration.ZERO);
        // A missing receipt is not a second human confirmation.
        if(p.remove("confirmedRetry")==null) throw new Refusal("CONFIRM_RETRY",null);
      }
    } else {
      p.putObject("pending").put("operation",op).put("key",key).set("body",body);
      save.accept(p);
    }
    var reply=remote.command(op,key,body);
    if("review".equals(op)) return new Reply(reply,reply);
    p.withObject("/pending").put("received",true);
    save.accept(p);
    try { return new Reply(reply,read(remote,key,op)); }
    catch(Refusal failure) {
      if("PROPOSAL_RECEIPT_NOT_FOUND".equals(failure.reason)) throw new Refusal("WAITING",Duration.ZERO);
      throw failure;
    }
  }

  private static JsonNode read(Gateway g,String key,String op) {
    var receipt=g.command("read",key+":read",JSON.createObjectNode().put("commandKey",key));
    require(!receipt.has("commandKey") || key.equals(receipt.path("commandKey").asText()),INTEGRITY);
    if(!"review".equals(op)) require(op.toUpperCase(Locale.ROOT).equals(receipt.path("operation").textValue())
        && receipt.path("result").isObject(),INTEGRITY);
    return receipt;
  }

  private static long version(JsonNode n) {
    require(n.isIntegralNumber() && n.canConvertToLong() && n.asLong()>=0,INTEGRITY);
    return n.longValue();
  }

  private static long current(JsonNode observation,String revision,String state) {
    require(state.equals(observation.path("state").textValue())
        && revision.equals(observation.path("revisionId").textValue()),INTEGRITY);
    return version(observation.path("rowVersion"));
  }

  private static void adopt(ObjectNode p,ObjectNode item,Gateway g,Consumer<ObjectNode> save,Clock clock) {
    var proof=item.required("discovery");
    var key=uuid(item.at("/adopt/Arguments/commandKey"));
    if(!p.has("pending") || p.has("confirmedRetry"))
      require(clock.instant().isBefore(Instant.parse(proof.get("expiresAt").asText())),INVALID);
    var response=send(p,g,save,"adopt",key,(ObjectNode)item.get("adopt"));
    var reply=response.result();
    var observed=response.observed();
    var revision=uuid(reply.path("revisionId"));
    for(var name:List.of("requestId","candidateId","semanticId","assessRef","bindingHash"))
      require(proof.required(name).equals(reply.get(name)),INTEGRITY);
    require(reply.equals(observed.get("result")) && "DRAFT".equals(reply.path("status").textValue())
        && "DISCOVERY".equals(reply.path("origin").textValue())
        && item.get("ordinal").equals(reply.get("targetOrdinal")),INTEGRITY);
    long initial=current(observed,revision,"DRAFT");
    require(initial==version(reply.path("expectedRowVersion")),INTEGRITY);
    item.put("revisionId",revision).put("artifactId",uuid(reply.path("artifactId")))
        .put("initialVersion",initial).put("created",key);
    item.withObject("/create").put("semanticVersion",text(reply.path("semanticVersion"),128));
  }

  private static void create(ObjectNode p,ObjectNode item,Gateway g,Consumer<ObjectNode> save) {
    var k=key(p,item,"C");
    var response=send(p,g,save,"create",k,(ObjectNode)item.get("create"));
    var reply=response.result();
    var id=uuid(reply.path("revisionId"));
    var observed=response.observed();
    require("DRAFT".equals(reply.path("status").asText()) && id.equals(observed.at("/result/revisionId").textValue())
        && reply.path("artifactId").equals(observed.at("/result/artifactId"))
        && item.at("/create/semanticId").equals(reply.path("semanticId"))
        && reply.get("semanticId").equals(observed.at("/result/semanticId")),INTEGRITY);
    item.put("revisionId",id).put("artifactId",uuid(reply.path("artifactId")))
        .put("initialVersion",current(observed,id,"DRAFT")).put("created",k);
    if(reply.hasNonNull("possibleDuplicates")) {
      var duplicates=reply.get("possibleDuplicates");
      require(duplicates.isArray() && duplicates.size()+p.path("publishedDuplicates").size()<=100,INTEGRITY);
      for(var duplicate:duplicates) {
        if("PENDING".equals(duplicate.path("status").asText())) p.put("pendingDuplicate",true);
        else {
          require("ACTIVE".equals(duplicate.path("status").asText()),INTEGRITY);
          p.withArray("publishedDuplicates").addObject().put("label",item.at("/create/labels/it").asText())
              .put("revisionId",uuid(duplicate.path("revisionId"))).put("semanticId",text(duplicate.path("semanticId"),2048));
        }
      }
    }
  }

  private static void validate(ObjectNode p,ObjectNode item,Gateway g,Consumer<ObjectNode> save) {
    var revision=uuid(item.path("revisionId"));
    var initial=version(item.get("initialVersion"));
    var k=key(p,item,"V"+initial+item.path("round").asText(""));
    var response=send(p,g,save,"validate",k,JSON.createObjectNode().put("revisionId",revision).put("expectedRowVersion",initial));
    var reply=response.result();
    require(revision.equals(reply.path("revision_id").textValue()) && initial==version(reply.path("validated_row_version")),INTEGRITY);
    require("PASS".equals(reply.path("status").asText()) && version(reply.path("error_count"))==0,INVALID);
    var run=uuid(reply.path("validation_run_id"));
    var observed=response.observed();
    require(run.equals(observed.at("/result/validation_run_id").asText())
        && revision.equals(observed.at("/result/revision_id").asText())
        && revision.equals(observed.path("revisionId").asText()),INTEGRITY);
    if("DRAFT".equals(observed.path("state").asText()) || "VALIDATED".equals(observed.path("state").asText())
        && !run.equals(observed.path("currentValidationRunId").asText()))
      throw new Refusal("DRAFT_VERSION_CONFLICT",Duration.ZERO);
    item.put("validationRunId",run).put("rowVersion",current(observed,revision,"VALIDATED")).put("validated",k);
  }

  private static ObjectNode member(JsonNode item) {
    return JSON.createObjectNode().put("revisionId",uuid(item.path("revisionId")))
        .put("expectedRowVersion",version(item.path("rowVersion"))).put("validationRunId",uuid(item.path("validationRunId")));
  }

  private static void group(ObjectNode p,JsonNode reply) {
    group(p.required("reviewContextRef").textValue(),reply);
  }

  private static void group(String context,JsonNode reply) {
    require(reply!=null && "REVIEW_BATCH".equals(reply.path("kind").textValue())
        && context.equals(reply.path("reviewContextRef").textValue()),INTEGRITY);
  }

  public static JsonNode readContext(Gateway remote,String key,String context) {
    require(context!=null && context.matches("[a-f0-9]{64}"),INTEGRITY);
    var reply=remote.command("read",key,JSON.createObjectNode().put("reviewContextRef",context));
    group(context,reply);
    return reply;
  }

  private static void add(ObjectNode p,ObjectNode item,Gateway g,Consumer<ObjectNode> save) {
    var k=key(p,item,"A"+item.path("addAttempt").asInt(1));
    var body=JSON.createObjectNode().put("batchAction","ADD").put("reviewContextRef",p.get("reviewContextRef").asText());
    body.set("item",member(item));
    var reply=send(p,g,save,"review",k,body).result();
    group(p,reply);
    var batch=uuid(reply.path("reviewBatchId"));
    require(!p.has("batch") || batch.equals(p.get("batch").textValue()),INTEGRITY);
    require("COLLECTING".equals(reply.path("state").textValue()),INTEGRITY);
    p.put("batch",batch);
    item.put("added",k);
  }

  private static Map<String,ObjectNode> manifest(ObjectNode p) {
    var map=new HashMap<String,ObjectNode>();
    for(var item:p.get("items")) require(map.put(uuid(item.path("revisionId")),(ObjectNode)item)==null,INTEGRITY);
    return map;
  }

  private static final String BATCH_CHANGED="SEM_REVIEW_BATCH_CHANGED";
  private static Refusal changed() { return new Refusal(BATCH_CHANGED,Duration.ZERO); }

  // Context reads already contain page zero. Following pages take the batch ID, never the context.
  public static JsonNode readPages(Gateway g,String context,String batch,String expected,String keyPrefix,
      JsonNode first,Consumer<JsonNode> consume) {
    String generation=null;
    int offset=0;
    while(true) {
      var page=offset==0 && first!=null ? first : g.command("read",keyPrefix+offset,
          JSON.createObjectNode().put("reviewBatchId",batch).put("itemsOffset",offset));
      group(context,page);
      require(batch.equals(page.path("reviewBatchId").textValue()) && page.path("items").isArray()
          && page.get("items").size()<=10 && offset==version(page.path("itemsOffset")),INTEGRITY);
      String next=page.path("version").asText();
      require(next.matches("[a-f0-9]{64}"),INTEGRITY);
      if(generation!=null && !generation.equals(next)) throw changed();
      generation=next;
      var actual=page.path("state").asText();
      if(!expected.equals(actual)) {
        if("EXPIRED".equals(actual)) throw new Refusal(EXPIRED,Duration.ZERO);
        if("UNDER_REVIEW".equals(actual) && "COLLECTING".equals(expected))
          throw new Refusal("SEM_REVIEW_BATCH_NOT_COLLECTING",Duration.ZERO);
        throw changed();
      }
      consume.accept(page);
      if(!page.hasNonNull("nextItemsOffset")) return page;
      long more=version(page.get("nextItemsOffset"));
      require(more>offset && more<100 && more==offset+page.get("items").size(),INTEGRITY);
      offset=(int)more;
    }
  }

  static String inspect(ObjectNode p,Gateway g,String expected) {
    var missing=manifest(p);
    var page=readPages(g,p.required("reviewContextRef").textValue(),uuid(p.path("batch")),expected,
        key(p,p,expected),null,part->checkRows(p,part,expected,missing));
    if(!missing.isEmpty() || version(page.path("itemCount"))!=p.get("items").size()) {
      if("COLLECTING".equals(expected) && !missing.isEmpty()
          && version(page.path("itemCount"))==p.get("items").size()-missing.size()) {
        for(var item:missing.values()) {
          item.remove("added");
          item.put("addAttempt",item.path("addAttempt").asInt(1)+1);
        }
        p.put("repair",true);
      }
      throw changed();
    }
    return page.get("version").asText();
  }

  private static void checkRows(ObjectNode p,JsonNode page,String expected,Map<String,ObjectNode> missing) {
    String itemState="COLLECTING".equals(expected)?"COLLECTED":expected;
    for(var row:page.get("items")) {
      var wanted=missing.remove(uuid(row.path("revisionId")));
      if(wanted==null) throw changed();
      if("NOT_READY".equals(row.path("itemState").asText()) ||
          !wanted.get("validationRunId").equals(row.path("currentValidationRunId"))
          || version(row.path("rowVersion"))!=version(wanted.get("rowVersion"))) {
        if("COLLECTING".equals(expected)) {
          p.put("repair",true).set("revalidate",wanted.get("revisionId"));
          throw new Refusal("SEM_REVIEW_BATCH_ITEMS_NOT_READY",Duration.ZERO);
        }
        throw changed();
      }
      if(!itemState.equals(row.path("itemState").asText())) throw changed();
    }
  }

  static ObjectNode referenceDefinition(JsonNode item) {
    ObjectNode definition=item.requiredAt("/create/definition").deepCopy();
    require("ReferenceDefinitionV1".equals(definition.path("contract").textValue())
        && !definition.has("definitionId") && !definition.has("revisionId") && !definition.has("version"),INTEGRITY);
    return definition.put("definitionId",uuid(item.path("artifactId"))).put("version",1)
        .put("revisionId",uuid(item.path("revisionId")));
  }

  private static boolean sameCardDefinition(JsonNode item,JsonNode actual) {
    if("ReferenceDefinitionV1".equals(item.at("/create/definition/contract").textValue()))
      return referenceDefinition(item).equals(actual);
    return sameDefinition(item.at("/create/definition"),actual);
  }

  private static boolean sameDefinition(JsonNode expected,JsonNode actual) {
    if(expected.equals(actual)) return true;
    if(!expected.path("unit").isObject() || expected.path("unit").has("iri") || !actual.at("/unit/iri").isTextual())
      return false;
    String iri=text(actual.at("/unit/iri"),2048);
    if(!java.net.URI.create(iri).isAbsolute()) return false;
    ObjectNode resolved=expected.deepCopy();
    resolved.withObject("/unit").put("iri",iri);
    return resolved.equals(actual);
  }

  static boolean card(ObjectNode p,JsonNode card,boolean decided,Instant now) {
    require("REVIEW_BATCH".equals(card.path("kind").asText()) && p.required("batch").equals(card.path("challenge_id"))
        && card.path("target_content_hash").asText().matches("[a-f0-9]{64}"),INTEGRITY);
    if(!decided) require("OPEN".equals(card.path("status").asText())
        && Instant.parse(card.required("expires_at").asText()).isAfter(now),EXPIRED);
    else require("DECIDED".equals(card.path("status").asText()),INTEGRITY);
    var missing=manifest(p);
    int count=missing.size();
    require(card.path("items").isArray() && card.get("items").size()==count && version(card.path("itemCount"))==count,LIMIT);
    var hash=card.get("target_content_hash");
    boolean matches=!p.has("hash") || p.get("hash").equals(hash);
    if(!decided) require(matches,EXPIRED);
    var positions=new HashSet<Integer>();
    var intent=new HashMap<String,JsonNode>();
    if(decided) {
      require(p.required("hash").equals(p.at("/decision/expectedContentHash")),INTEGRITY);
      for(var item:p.requiredAt("/decision/items"))
        require(p.required("choice").equals(item.path("decision")) && intent.put(uuid(item.path("revisionId")),item)==null,INTEGRITY);
    }
    for(var row:card.get("items")) {
      int pos=row.path("position").asInt();
      var wanted=missing.remove(uuid(row.path("revision_id")));
      require(wanted!=null && row.path("position").isInt() && pos>=1 && pos<=count && positions.add(pos)
          && (!wanted.has("position") || wanted.get("position").asInt()==pos),INTEGRITY);
      var create=wanted.path("create");
      // The adopted draft belongs to Semantic. Pin its authenticated card before HUMAN
      // review, then compare the same definition again before accepting a decision.
      if(wanted.has("adopt") && !create.has("definition")) {
        require(!decided && row.path("definition_json").isObject() && row.path("label_json").isObject()
            && wanted.required("artifactId").equals(row.path("artifact_id"))
            && create.required("semanticVersion").equals(row.path("semantic_version")),INTEGRITY);
        ((ObjectNode)create).set("definition",row.get("definition_json"));
        ((ObjectNode)create).set("labels",row.get("label_json"));
      }
      require(create.path("semanticId").equals(row.path("semantic_id")) && create.path("labels").equals(row.path("label_json"))
          && create.path("artifactType").equals(row.path("artifact_type"))
          && sameCardDefinition(wanted,row.path("definition_json")) && !row.hasNonNull("replacesActiveRevision"),INTEGRITY);
      if(row.has("artifact_id")) require(wanted.required("artifactId").equals(row.get("artifact_id")),INTEGRITY);
      if(row.has("row_version")) require(version(wanted.path("rowVersion"))==version(row.get("row_version")),INTEGRITY);
      if(row.has("semantic_version")) require(create.get("semanticVersion").equals(row.get("semantic_version")),INTEGRITY);
      if(decided) {
        var item=intent.remove(row.get("revision_id").textValue());
        require(item!=null && item.required("position").equals(row.get("position"))
            && Set.of("APPROVED","REJECTED","CHANGES_REQUESTED").contains(row.path("decision").asText())
            && (!row.hasNonNull("comment") || row.get("comment").isTextual()),INTEGRITY);
        matches &= item.required("decision").equals(row.get("decision"))
            && Objects.equals(item.path("comment").textValue(),row.path("comment").textValue());
      }
      wanted.put("position",pos);
    }
    require(intent.isEmpty(),INTEGRITY);
    if(!decided) {
      p.set("hash",hash);
      p.set("expiresAt",card.get("expires_at"));
      return true;
    }
    if(p.has("decisionReceipt")) require(matches && p.has("sent"),INTEGRITY);
    if(!matches || !p.has("sent")) return false;
    if("APPROVED".equals(p.get("choice").asText()))
      for(var row:card.get("items")) publication(p,row.path("publicationSetId"));
    return true;
  }

  private static void submitted(ObjectNode p,JsonNode reply,String k,boolean renew) {
    group(p,reply);
    String id=uuid(reply.path("reviewBatchId"));
    require(renew!=id.equals(p.required("batch").textValue()) && "UNDER_REVIEW".equals(reply.path("state").textValue())
        && version(reply.path("itemCount"))==p.get("items").size() && !reply.hasNonNull("remainingBatchId")
        && version(reply.at("/counts/underReview"))==p.get("items").size(),INTEGRITY);
    if(renew) {
      // A complete successor observation is already returned by RESUBMIT.
      if(reply.path("items").isArray() && reply.get("items").size()==p.get("items").size()) {
        checkRows(p,reply,"UNDER_REVIEW",manifest(p));
        p.put("observedSuccessor",id);
      }
      p.set("previousBatch",p.get("batch"));
      p.put("renewal",p.path("renewal").asInt()+1);
    }
    p.put("batch",id).put("submitted",k);
    p.remove("repair");
    p.remove(List.of("renew","submission"));
  }

  private static void submit(ObjectNode p,Gateway g,Consumer<ObjectNode> save) {
    boolean renew=p.has("renew");
    var k=key(p,p,renew?"R"+(p.path("renewal").asInt()+1):"S"+p.path("submitAttempt").asInt(1));
    if(!p.has("submission")) {
      String generation=inspect(p,g,renew?"EXPIRED":"COLLECTING");
      var body=p.putObject("submission").put("batchAction",renew?"RESUBMIT":"SUBMIT")
          .put("reviewContextRef",p.get("reviewContextRef").asText()).put("reviewBatchId",p.get("batch").asText())
          .put("requireComplete",true).put("expectedItemCount",p.get("items").size()).put("expectedBatchVersion",generation);
      var expected=body.putArray("expectedItems");
      for(var item:p.get("items")) expected.add(member(item));
    }
    var reply=send(p,g,save,"review",k,(ObjectNode)p.get("submission")).result();
    submitted(p,reply,k,renew);
  }

  private static void revalidate(ObjectNode p,Gateway remote) {
    for(var node:p.get("items")) if(p.get("revalidate").equals(node.get("revisionId"))) {
      var item=(ObjectNode)node;
      var observation=read(remote,item.required("created").asText(),item.has("adopt")?"adopt":"create");
      String state=observation.path("state").asText();
      require(Set.of("DRAFT","VALIDATED").contains(state),INTEGRITY);
      item.put("initialVersion",current(observation,uuid(item.get("revisionId")),state));
      int round=item.path("addAttempt").asInt(1)+1;
      item.put("round","."+round).put("addAttempt",round);
      item.remove(List.of("added","validated","validationRunId","rowVersion"));
      p.remove("revalidate");
      return;
    }
    throw new IllegalArgumentException(INTEGRITY);
  }

  private static void prepareNext(ObjectNode p,Gateway remote,Consumer<ObjectNode> save,Clock clock) {
    if(p.has("recoverContext")) {
      var reply=readContext(remote,key(p,p,"context"),p.required("reviewContextRef").textValue());
      String actual=reply.path("state").asText();
      if(!Set.of("COLLECTING","UNDER_REVIEW","EXPIRED").contains(actual)) throw changed();
      String batch=uuid(reply.path("reviewBatchId"));
      require(!p.has("batch") || batch.equals(p.get("batch").asText()),INTEGRITY);
      p.put("batch",batch);
      if("UNDER_REVIEW".equals(actual)) p.put("submitted","reconcile");
      if("EXPIRED".equals(actual)) renew(p);
      p.remove("recoverContext");
      return;
    }
    if(!p.has("maxItems")) {
      var reply=readContext(remote,key(p,p,"context"),p.required("reviewContextRef").textValue());
      require("NONE".equals(reply.path("state").textValue()),INTEGRITY);
      var max=version(reply.path("maxItems"));
      require(max>=2 && max<=100 && max>=p.get("items").size(),LIMIT);
      p.put("maxItems",max);
      return;
    }
    if(p.has("renew")) { submit(p,remote,save); return; }
    if(!p.has("submitted")) {
      if(p.has("revalidate")) { revalidate(p,remote); return; }
      for(var item:p.get("items")) if(!item.has("created")) {
        if(item.has("adopt")) adopt(p,(ObjectNode)item,remote,save,clock);
        else create(p,(ObjectNode)item,remote,save);
        return;
      }
      for(var item:p.get("items")) if(!item.has("validated")) { validate(p,(ObjectNode)item,remote,save); return; }
      for(var item:p.get("items")) if(!item.has("added")) { add(p,(ObjectNode)item,remote,save); return; }
      submit(p,remote,save);
      return;
    }
    if(!p.get("batch").equals(p.get("observedSuccessor"))) inspect(p,remote,"UNDER_REVIEW");
    var fresh=remote.card(p.get("batch").asText());
    require(p.get("batch").equals(fresh.path("challenge_id")) && "REVIEW_BATCH".equals(fresh.path("kind").asText()),INTEGRITY);
    if(expired(fresh,clock.instant())) { renew(p); return; }
    card(p,fresh,false,clock.instant());
    move(p,READY);
  }

  private static boolean expired(JsonNode card,Instant now) {
    return "EXPIRED".equals(card.path("status").asText()) || "OPEN".equals(card.path("status").asText())
        && !Instant.parse(card.required("expires_at").asText()).isAfter(now);
  }

  private static void forgetChoice(ObjectNode p) {
    p.remove(List.of("choice","decision","sent","hash","expiresAt","stale"));
    for(var item:p.get("items")) ((ObjectNode)item).remove("position");
    p.put("reconfirm",true);
  }

  static void renew(ObjectNode p) {
    if(state(p)!=PREPARING) move(p,PREPARING);
    forgetChoice(p);
    p.remove(List.of("submitted","submission","pending"));
    p.put("renew",true);
  }

  private static void publication(ObjectNode p,JsonNode set) {
    String value=uuid(set);
    require(!p.has("publicationSetId") || p.get("publicationSetId").equals(set),INTEGRITY);
    p.put("publicationSetId",value);
  }

  private static void decisionReply(ObjectNode p,JsonNode reply) {
    var missing=manifest(p);
    require(p.get("batch").equals(reply.path("reviewBatchId")) && "DECIDED".equals(reply.path("state").asText())
        && reply.path("items").isArray() && reply.get("items").size()==missing.size()
        && (!reply.has("targetContentHash") || p.get("hash").equals(reply.get("targetContentHash"))),INTEGRITY);
    boolean approved="APPROVED".equals(p.get("choice").asText());
    if(approved) {
      publication(p,reply.path("publicationSetId"));
      require(reply.path("manifestHash").asText().matches("[a-f0-9]{64}"),INTEGRITY);
      p.set("manifestHash",reply.get("manifestHash"));
    }
    for(var result:reply.get("items")) {
      var item=missing.remove(uuid(result.path("revisionId")));
      require(item!=null && item.required("position").equals(result.path("position"))
          && p.get("choice").equals(result.path("decision")),INTEGRITY);
      if(approved) {
        var entry=result.path("publication");
        require(item.get("revisionId").equals(entry.path("revisionId"))
            && item.at("/create/semanticId").equals(entry.path("semanticId"))
            && item.at("/create/semanticVersion").equals(entry.path("semanticVersion")),INTEGRITY);
        publication(p,entry.path("publicationSetId"));
      }
    }
    p.put("decisionReceipt",hash(reply));
  }

  private static void publish(ObjectNode p,Gateway remote,Consumer<ObjectNode> save,Clock clock) {
    String batch=uuid(p.get("batch"));
    var current=remote.card(batch);
    require(batch.equals(current.path("challenge_id").asText()) && "REVIEW_BATCH".equals(current.path("kind").asText()),INTEGRITY);
    if(!"DECIDED".equals(current.path("status").asText())) {
      require(!p.has("decisionReceipt"),INTEGRITY);
      if(expired(current,clock.instant())) { renew(p); return; }
      if(p.has("sent") || p.has("stale") || !p.get("hash").equals(current.path("target_content_hash"))) {
        forgetChoice(p);
        card(p,current,false,clock.instant());
        move(p,READY);
        return;
      }
      card(p,current,false,clock.instant());
      p.put("sent",true);
      save.accept(p);
      var result=remote.decide(batch,(ObjectNode)p.get("decision"));
      decisionReply(p,result);
      save.accept(p);
      current=remote.card(batch);
    }
    // Validate the entire manifest before treating a different intent as another reviewer's decision.
    if(!card(p,current,true,clock.instant())) {
      p.put("conflictingCard",hash(current));
      move(p,CANCELLED);
      p.put("correction","CSV_TERM_DECISION_CONFLICT");
      return;
    }
    var proof=p.putObject("decisionProof").put("reviewBatchId",batch).put("cardDigest",hash(current))
        .put("targetContentHash",p.get("hash").asText()).put("choice",p.get("choice").asText());
    proof.set("items",p.at("/decision/items"));
    if("APPROVED".equals(p.get("choice").asText())) move(p,REFRESHING);
    else {
      move(p,CANCELLED);
      p.put("correction","TERM_REJECTED");
    }
  }

  // A definite owner rejection invalidates the frozen request. Transport failures keep it intact.
  static void reconcile(ObjectNode p,Refusal f) {
    if(!f.details.isEmpty()) p.set("problem",f.details);
    switch(f.reason) {
      case "APPROVAL_CHALLENGE_NOT_OPEN","SEM_REVIEW_BATCH_ALREADY_DECIDED",EXPIRED -> {
        if(state(p)==PUBLISHING) p.put("stale",true);
        else if(p.has("batch")) renew(p);
      }
      case "SEM_REVIEW_BATCH_ALREADY_RESUBMITTED" -> {
        String successor=uuid(f.details.path("successorBatchId"));
        require(p.has("renew") && !successor.equals(p.path("batch").asText()),INTEGRITY);
        p.set("previousBatch",p.get("batch"));
        p.put("batch",successor).put("submitted","successor").put("renewal",p.path("renewal").asInt()+1);
        p.remove(List.of("pending","submission","renew"));
      }
      case "SEM_REVIEW_BATCH_NOT_COLLECTING" -> {
        p.put("recoverContext",true);
        p.put("repair",true);
        p.remove(List.of("pending","submission"));
      }
      case "DRAFT_VERSION_CONFLICT","CURRENT_GREEN_VALIDATION_REQUIRED","SEM_REVIEW_BATCH_ITEMS_NOT_READY",BATCH_CHANGED -> {
        if(p.has("submission")) {
          if(p.has("renew")) p.put("renewal",p.path("renewal").asInt()+1);
          else p.put("submitAttempt",p.path("submitAttempt").asInt(1)+1);
        } else if(p.has("pending")) {
          var body=p.at("/pending/body");
          p.put("repair",true).put("revalidate",uuid(body.has("item")?body.at("/item/revisionId"):body.path("revisionId")));
        }
        p.remove(List.of("pending","submission"));
      }
    }
  }

  static void step(ObjectNode p,Gateway remote,Consumer<ObjectNode> save) {
    step(p,remote,save,Clock.systemUTC());
  }

  static void step(ObjectNode p,Gateway remote,Consumer<ObjectNode> save,Clock clock) {
    switch(state(p)) {
      case PREPARING -> prepareNext(p,remote,save,clock);
      case PUBLISHING -> publish(p,remote,save,clock);
      case REFRESHING -> {
        var ids=new ArrayList<String>();
        for(var item:p.get("items")) if(item.has("ordinal")) ids.add(uuid(item.path("revisionId")));
        var page=remote.published(ids);
        if(!page.path("missing").isEmpty() && p.has("decisionProof")) throw new Refusal("WAITING",Duration.ZERO);
        if(!p.has("columns") && !p.has("decisionProof")) {
          // Reuse is pinned to the revision selected by the person, never a search ranking.
          require(ids.size()==1 && ids.getFirst().equals(page.at("/terms/0/revisionId").textValue()),INVALID);
          var term=page.at("/terms/0");
          if(p.has("discoveryPublication")) for(var key:List.of("semanticId","semanticVersion","revisionId"))
            require(p.get("discoveryPublication").required(key).equals(term.get(key)),INVALID);
          p.withObject("/items/0/create").put("semanticId",text(term.path("semanticId"),2048))
              .put("semanticVersion",text(term.path("semanticVersion"),128));
        }
        p.set("meaningTargets",targets(p,page));
      }
      default -> throw new IllegalArgumentException(CHANGED);
    }
    p.remove(List.of("pending","confirmedRetry"));
  }
}
