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
    JsonNode command(String operation,String key,ObjectNode body);
    JsonNode card(String batch);
    JsonNode decide(String batch,ObjectNode body);
    JsonNode published(List<String> revisions);
    JsonNode search(String query,String domain);
  }
  public static final class Refusal extends RuntimeException {
    public final String reason;
    public final Duration delay;
    public Refusal(String reason,Duration delay) {
      super(reason);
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

  // Write the exact request and key before dispatch. A replay reads the receipt first, never guesses the effect.
  private static JsonNode send(ObjectNode p,Gateway remote,Consumer<ObjectNode> save,String op,String key,ObjectNode body) {
    if(p.has("pending")) {
      var pending=p.get("pending");
      require(key.equals(pending.path("key").asText()) && op.equals(pending.path("operation").asText())
          && canonical(body).equals(canonical(pending.required("body"))),INTEGRITY);
      try {
        var receipt=read(remote,key);
        return receipt.has("result")?receipt.required("result"):receipt;
      } catch(Refusal failure) {
        if(!"PROPOSAL_RECEIPT_NOT_FOUND".equals(failure.reason)) throw failure;
      }
    } else {
      p.putObject("pending").put("operation",op).put("key",key).set("body",body);
      save.accept(p);
    }
    return remote.command(op,key,body);
  }

  private static JsonNode read(Gateway g,String key) {
    var receipt=g.command("read",key+":read",JSON.createObjectNode().put("commandKey",key));
    require(!receipt.has("commandKey") || key.equals(receipt.path("commandKey").asText()),INTEGRITY);
    return receipt;
  }

  private static long version(JsonNode n) {
    require(n.isIntegralNumber() && n.canConvertToLong() && n.asLong()>=0,INTEGRITY);
    return n.longValue();
  }

  private static JsonNode current(Gateway g,String key,String revision) {
    var state=read(g,key);
    require(!state.path("historicalSnapshot").asBoolean() && !state.path("ownerStateMustBeRechecked").asBoolean()
        && revision.equals(state.path("revisionId").asText()),INTEGRITY);
    version(state.path("rowVersion"));
    return state;
  }

  private static void create(ObjectNode p,ObjectNode item,Gateway g,Consumer<ObjectNode> save) {
    var k=key(p,item,"C");
    var reply=send(p,g,save,"create",k,(ObjectNode)item.get("create"));
    if(reply.hasNonNull("possibleDuplicates")) {
      var duplicates=reply.get("possibleDuplicates");
      require(duplicates.isArray(),INTEGRITY);
      require(duplicates.isEmpty(),"SEMANTIC_ID_CONFLICT");
    }
    var id=uuid(reply.path("revisionId"));
    require("DRAFT".equals(reply.path("status").asText()),INTEGRITY);
    var observed=current(g,k,id);
    require("DRAFT".equals(observed.path("status").asText()),INTEGRITY);
    item.put("revisionId",id).put("artifactId",uuid(reply.path("artifactId")))
        .put("initialVersion",version(observed.path("rowVersion"))).put("created",k);
  }

  private static void validate(ObjectNode p,ObjectNode item,Gateway g,Consumer<ObjectNode> save) {
    var revision=uuid(item.path("revisionId"));
    var initial=version(item.get("initialVersion"));
    var k=key(p,item,"V"+initial);
    var reply=send(p,g,save,"validate",k,JSON.createObjectNode().put("revisionId",revision).put("expectedRowVersion",initial));
    require(revision.equals(reply.path("revision_id").textValue()) && initial==version(reply.path("validated_row_version")),INTEGRITY);
    require("PASS".equals(reply.path("status").asText()) && version(reply.path("error_count"))==0,INVALID);
    var run=uuid(reply.path("validation_run_id"));
    var observed=current(g,k,revision);
    require(run.equals(observed.path("currentValidationRunId").asText()),INTEGRITY);
    item.put("validationRunId",run).put("rowVersion",version(observed.path("rowVersion"))).put("validated",k);
  }

  private static ObjectNode member(JsonNode item) {
    return JSON.createObjectNode().put("revisionId",uuid(item.path("revisionId")))
        .put("expectedRowVersion",version(item.path("rowVersion"))).put("validationRunId",uuid(item.path("validationRunId")));
  }

  private static void add(ObjectNode p,ObjectNode item,Gateway g,Consumer<ObjectNode> save) {
    var k=key(p,item,"A1");
    var body=JSON.createObjectNode().put("batchAction","ADD").put("reviewContextRef",p.get("reviewContextRef").asText());
    body.set("item",member(item));
    var reply=send(p,g,save,"review",k,body);
    var batch=uuid(reply.path("reviewBatchId"));
    require(!p.has("batch") || batch.equals(p.get("batch").textValue()),INTEGRITY);
    p.put("batch",batch);
    item.put("added",k);
  }

  private static Map<String,ObjectNode> manifest(ObjectNode p) {
    var map=new HashMap<String,ObjectNode>();
    for(var item:p.get("items")) require(map.put(uuid(item.path("revisionId")),(ObjectNode)item)==null,INTEGRITY);
    return map;
  }

  static long inspect(ObjectNode p,Gateway g,String status) {
    var batch=uuid(p.path("batch"));
    long generation=-1;
    var missing=manifest(p);
    int offset=0;
    while(true) {
      var body=JSON.createObjectNode().put("reviewBatchId",batch).put("itemsOffset",offset);
      var page=g.command("read",key(p,p,status+offset),body);
      require(batch.equals(page.path("reviewBatchId").textValue()) && status.equals(page.path("status").textValue())
          && page.path("items").isArray() && page.get("items").size()<=10,INTEGRITY);
      long next=version(page.path("version"));
      if(generation>=0 && generation!=next) throw new Refusal("WAITING",Duration.ZERO);
      generation=next;
      for(var row:page.get("items")) {
        var wanted=missing.remove(uuid(row.path("revisionId")));
        require(wanted!=null && wanted.get("validationRunId").equals(row.path("validationRunId"))
            && (!row.has("expectedRowVersion") || version(row.get("expectedRowVersion"))==version(wanted.get("rowVersion"))),INTEGRITY);
      }
      if(!page.hasNonNull("nextItemsOffset")) break;
      long more=version(page.get("nextItemsOffset"));
      require(more>offset && more<=4095 && more==offset+page.get("items").size(),INTEGRITY);
      offset=(int)more;
    }
    require(missing.isEmpty(),LIMIT);
    return generation;
  }

  static void card(ObjectNode p,JsonNode card,boolean decided,Instant now) {
    require("REVIEW_BATCH".equals(card.path("kind").asText()) && p.required("batch").equals(card.path("challenge_id"))
        && card.path("target_content_hash").asText().matches("[a-f0-9]{64}"),INTEGRITY);
    if(!decided) require("OPEN".equals(card.path("status").asText())
        && Instant.parse(card.required("expires_at").asText()).isAfter(now),EXPIRED);
    else require("DECIDED".equals(card.path("status").asText()),INTEGRITY);
    var missing=manifest(p);
    int count=missing.size();
    require(card.path("items").isArray() && card.get("items").size()==count && version(card.path("itemCount"))==count,LIMIT);
    var hash=card.get("target_content_hash");
    require(!p.has("hash") || p.get("hash").equals(hash),EXPIRED);
    var positions=new HashSet<Integer>();
    for(var row:card.get("items")) {
      int pos=row.path("position").asInt();
      var wanted=missing.remove(uuid(row.path("revision_id")));
      require(wanted!=null && row.path("position").isInt() && pos>=1 && pos<=count && positions.add(pos)
          && (!wanted.has("position") || wanted.get("position").asInt()==pos),INTEGRITY);
      var create=wanted.path("create");
      require(create.path("semanticId").equals(row.path("semantic_id")) && create.path("labels").equals(row.path("label_json"))
          && create.path("artifactType").equals(row.path("artifact_type"))
          && create.path("definition").equals(row.path("definition_json")) && !row.hasNonNull("replacesActiveRevision"),INTEGRITY);
      if(row.has("semantic_version")) require(create.get("semanticVersion").equals(row.get("semantic_version")),INTEGRITY);
      if(decided) require(p.get("choice").equals(row.path("decision"))
          && (!row.hasNonNull("comment") || p.at("/decision/items/0/comment").equals(row.path("comment"))),INTEGRITY);
      wanted.put("position",pos);
    }
    p.set("hash",hash);
    if(!decided) p.set("expiresAt",card.get("expires_at"));
  }

  private static void submit(ObjectNode p,Gateway g,Consumer<ObjectNode> save) {
    var k=key(p,p,"S1");
    if(!p.has("submission")) {
      long version=inspect(p,g,"COLLECTING");
      var body=p.putObject("submission").put("batchAction","SUBMIT")
          .put("reviewContextRef",p.get("reviewContextRef").asText()).put("reviewBatchId",p.get("batch").asText())
          .put("requireComplete",true).put("expectedItemCount",p.get("items").size()).put("expectedBatchVersion",version);
      // The exact validated ADD members in the frozen generation, never a partial card.
      var expected=body.putArray("expectedItems");
      for(var item:p.get("items")) expected.add(member(item));
    }
    var reply=send(p,g,save,"review",k,(ObjectNode)p.get("submission"));
    require(p.get("batch").equals(reply.path("reviewBatchId")),INTEGRITY);
    p.put("submitted",k);
  }

  private static void prepareNext(ObjectNode p,Gateway remote,Consumer<ObjectNode> save) {
    if(!p.has("maxItems")) {
      var context=JSON.createObjectNode().put("reviewContextRef",p.get("reviewContextRef").textValue());
      var group=remote.command("read",key(p,p,"context"),context);
      require("NONE".equals(group.path("status").textValue()),INTEGRITY);
      var max=version(group.path("maxItems"));
      require(max>=2 && max<=100 && max>=p.get("items").size(),LIMIT);
      p.put("maxItems",max);
      return;
    }
    for(var item:p.get("items")) if(!item.has("created")) { create(p,(ObjectNode)item,remote,save); return; }
    for(var item:p.get("items")) if(!item.has("validated")) { validate(p,(ObjectNode)item,remote,save); return; }
    for(var item:p.get("items")) if(!item.has("added")) { add(p,(ObjectNode)item,remote,save); return; }
    if(!p.has("submitted")) { submit(p,remote,save); return; }
    inspect(p,remote,"UNDER_REVIEW");
    card(p,remote.card(p.get("batch").asText()),false,Instant.now());
    move(p,READY);
  }

  private static void publish(ObjectNode p,Gateway remote,Consumer<ObjectNode> save) {
    String batch=uuid(p.get("batch"));
    var current=remote.card(batch);
    if("DECIDED".equals(current.path("status").asText())) {
      require(p.has("sent"),INTEGRITY);
      card(p,current,true,Instant.now());
    } else {
      card(p,current,false,Instant.now());
      p.put("sent",true);
      save.accept(p);
      var result=remote.decide(batch,(ObjectNode)p.get("decision"));
      if(result.has("decisionRef")) p.put("decisionRef",text(result.get("decisionRef"),2048));
      current=remote.card(batch);
      card(p,current,true,Instant.now());
    }
    if(current.has("decisionRef")) {
      require(!p.has("decisionRef") || p.get("decisionRef").equals(current.get("decisionRef")),INTEGRITY);
      p.put("decisionRef",text(current.get("decisionRef"),2048));
    }
    require(p.has("decisionRef"),INTEGRITY);
    if("APPROVED".equals(p.get("choice").asText())) move(p,REFRESHING);
    else move(p,CANCELLED);
  }

  static void step(ObjectNode p,Gateway remote,Consumer<ObjectNode> save) {
    switch(state(p)) {
      case PREPARING -> prepareNext(p,remote,save);
      case PUBLISHING -> publish(p,remote,save);
      case REFRESHING -> {
        var ids=new ArrayList<String>();
        for(var item:p.get("items")) if(item.has("ordinal")) ids.add(uuid(item.path("revisionId")));
        p.set("meaningTargets",targets(p,remote.published(ids)));
      }
      default -> throw new IllegalArgumentException(CHANGED);
    }
    p.remove("pending");
    clearWait(p);
  }
}
