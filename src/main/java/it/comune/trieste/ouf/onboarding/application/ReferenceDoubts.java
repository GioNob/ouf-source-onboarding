package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.CsvHuman.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.time.*;
import java.nio.charset.StandardCharsets;
import org.springframework.jdbc.core.simple.JdbcClient;
import it.comune.trieste.ouf.authorization.PrincipalContext;

/** Only the opaque selectors of pages actually shown are kept. UDP owns all values, grants and decisions. */
public final class ReferenceDoubts {
  private static final String BAD_PAGE="REFERENCE_ARGUMENTS", INVALID="REFERENCE_CHOICE_INVALID";
  private final JdbcClient db;
  public ReferenceDoubts(JdbcClient db) { this.db=db; }

  public static ObjectNode read(byte[] raw) {
    require(raw.length<=1<<20,"ROW_SIZE");
    return parse(raw);
  }

  private static void tuple(JsonNode tuple) {
    ReferenceBindingV1.array(tuple,1,16);
    for(var value:tuple) require(value.isValueNode(),BAD_PAGE);
  }

  static Instant page(JsonNode query,JsonNode page,Instant now) {
    fields(page,"contract","listId","page","groups","arrivedLater","expiresAt","nextPage","items");
    require("ReferenceDoubtsV1".equals(page.get("contract").textValue()),BAD_PAGE);
    id(page.get("listId").textValue());
    long n=number(page.get("page"),1,1000000);
    require(query.has("listId")?query.get("listId").equals(page.get("listId")) && n==query.get("page").longValue():n==1,
        "REFERENCE_CURSOR_STALE");
    if(!page.get("nextPage").isNull()) number(page.get("nextPage"),n+1,Math.min(n+1,1000000));
    long count=number(page.get("groups"),0,MAX);
    number(page.get("arrivedLater"),0,MAX);
    String date=page.get("expiresAt").asText("");
    require(date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}([.][0-9]{1,9})?Z"),BAD_PAGE);
    Instant expiry=Instant.parse(date);
    require(now.isBefore(expiry),"REFERENCE_LIST_EXPIRED");
    require(!expiry.isAfter(now.plusSeconds(900)),BAD_PAGE);
    ReferenceBindingV1.array(page.get("items"),0,(int)Math.min(25,count));
    var groups=new HashSet<UUID>();
    for(var item:page.get("items")) {
      fields(item,"groupId","version","groupHash","ruleId","ruleVersion","reason","ordinal","original","rows","complete","candidates");
      require(groups.add(id(item.get("groupId").textValue())),BAD_PAGE);
      id(item.get("ruleId").textValue());
      number(item.get("version"),1,MAX);
      number(item.get("ruleVersion"),1,MAX);
      ReferenceBindingV1.digest(item.get("groupHash"));
      number(item.get("ordinal"),0,511);
      number(item.get("rows"),1,MAX);
      require(item.get("complete").isBoolean() && Set.of("MULTIPLE","TYPE","CONTRADICTED").contains(item.get("reason").asText("")),BAD_PAGE);
      tuple(item.get("original"));
      ReferenceBindingV1.array(item.get("candidates"),0,25);
      var options=new HashSet<UUID>();
      for(var candidate:item.get("candidates")) {
        fields(candidate,"optionId","label","detail");
        require(options.add(id(candidate.get("optionId").textValue())),BAD_PAGE);
        ReferenceBindingV1.text(candidate.get("label"),256);
        if(!candidate.get("detail").isNull()) ReferenceBindingV1.text(candidate.get("detail"),512);
      }
    }
    return expiry;
  }

  public static void command(JsonNode c) {
    fields(c,"contract","commandKey","listId","page","groupId","expectedVersion","groupHash","choice","optionId","reason");
    require("ReferenceDecisionV1".equals(c.get("contract").textValue()),BAD_PAGE);
    for(String k:List.of("commandKey","listId","groupId")) id(c.get(k).textValue());
    number(c.get("page"),1,1000000);
    number(c.get("expectedVersion"),1,MAX-1);
    ReferenceBindingV1.digest(c.get("groupHash"));
    var option=c.get("optionId");
    String reason=c.get("reason").asText("");
    require(switch(c.get("choice").asText("")) {
      case "SELECT" -> !option.isNull() && id(option.textValue())!=null && Set.of("CONFIRMED_TARGET","CONFIRMED_CONTEXT").contains(reason);
      case "REJECT" -> option.isNull() && Set.of("NO_VALID_TARGET","NOT_A_REFERENCE").contains(reason);
      case "REVIEW_RULE" -> option.isNull() && Set.of("WRONG_PROFILE","WRONG_TARGET_TYPE","WRONG_CARDINALITY").contains(reason);
      default -> false;
    },INVALID);
  }

  static ObjectNode selector(JsonNode group) {
    var seen=JSON.createObjectNode();
    for(String k:List.of("groupId","version","groupHash","ruleId","ruleVersion","complete","rows")) seen.set(k,group.get(k));
    var options=seen.putArray("options");
    for(var candidate:group.get("candidates")) options.add(candidate.get("optionId"));
    return seen;
  }

  static void matches(JsonNode seen,JsonNode c) {
    require(seen.get("groupId").equals(c.get("groupId")) && seen.get("version").longValue()==c.get("expectedVersion").longValue()
        && seen.get("groupHash").equals(c.get("groupHash")),"REFERENCE_GROUP_CHANGED");
    if("SELECT".equals(c.get("choice").asText())) {
      require(seen.get("complete").booleanValue(),INVALID);
      for(var option:seen.get("options")) if(option.equals(c.get("optionId"))) return;
      throw new IllegalArgumentException(INVALID);
    }
  }

  private static String owner(PrincipalContext actor) {
    return hash(JSON.createArrayNode().add(actor.tenantId()).add(actor.issuer()).add(actor.subjectId()));
  }

  public void remember(PrincipalContext actor,JsonNode query,JsonNode response) {
    Instant expiry=page(query,response,Instant.now());
    db.sql("""
        delete from ouf_onboarding.csv_reference_seen where expires_at<=clock_timestamp()
          and (command_key is null or expires_at<=clock_timestamp()-interval '24 hours')
        """).update();
    for(var group:response.get("items")) {
      var seen=canonical(selector(group));
      require(db.sql("""
          insert into ouf_onboarding.csv_reference_seen as old (owner_hash,list_id,page,group_id,selector,expires_at)
          values(:u,:l,:p,:g,:seen,:x)
          on conflict (owner_hash,list_id,page,group_id) do update set expires_at=least(old.expires_at,excluded.expires_at)
            where old.selector=excluded.selector
          """).param("u",owner(actor)).param("l",id(response.get("listId").textValue())).param("p",response.get("page").intValue())
          .param("g",id(group.get("groupId").textValue())).param("seen",seen).param("x",java.sql.Timestamp.from(expiry)).update()==1,
          "REFERENCE_GROUP_CHANGED");
    }
  }

  public ObjectNode shown(PrincipalContext actor,JsonNode command) {
    command(command);
    var key=id(command.get("commandKey").textValue());
    var digest=hash(command);
    var query=db.sql("""
        select selector,command_key,command_hash,expires_at>clock_timestamp()
        from ouf_onboarding.csv_reference_seen where owner_hash=:u and list_id=:l and page=:p and group_id=:g
          and expires_at>clock_timestamp()-interval '24 hours'
        """).param("u",owner(actor)).param("l",id(command.get("listId").textValue())).param("p",command.get("page").intValue())
        .param("g",id(command.get("groupId").textValue()));
    record Seen(String selector,UUID key,String digest,boolean fresh) {}
    var seen=query.query((r,i)->new Seen(r.getString(1),r.getObject(2,UUID.class),r.getString(3),r.getBoolean(4)))
        .optional().orElseThrow(()->new IllegalArgumentException("REFERENCE_LIST_EXPIRED"));
    var item=parseFile(seen.selector);
    matches(item,command);
    if(seen.key!=null) {
      require(seen.key.equals(key) && digest.equals(seen.digest),"REFERENCE_GROUP_CHANGED");
    } else {
      require(seen.fresh,"REFERENCE_LIST_EXPIRED");
      require(db.sql("""
          update ouf_onboarding.csv_reference_seen set command_key=:key,command_hash=:digest
          where owner_hash=:u and list_id=:l and page=:p and group_id=:g and selector=:selector
            and expires_at>clock_timestamp() and (command_key is null or command_key=:key and command_hash=:digest)
          """).param("u",owner(actor)).param("l",id(command.get("listId").textValue())).param("p",command.get("page").intValue())
          .param("g",id(command.get("groupId").textValue())).param("selector",seen.selector)
          .param("key",key).param("digest",digest).update()==1,"REFERENCE_GROUP_CHANGED");
    }
    return item;
  }

  public void receipt(PrincipalContext actor,JsonNode seen,JsonNode command,JsonNode result,int status) {
    fields(result,"commandKey","groupId","version","decisionRef","state","affected");
    require(command.get("commandKey").equals(result.get("commandKey")) && command.get("groupId").equals(result.get("groupId"))
        && number(result.get("version"),1,MAX)==command.get("expectedVersion").longValue()+1,"REFERENCE_GROUP_CHANGED");
    id(result.get("decisionRef").textValue());
    number(result.get("affected"),0,seen.get("rows").longValue());
    String state=result.get("state").asText("");
    require(status==202?"APPLYING".equals(state):Set.of("DECIDED","NEEDS_REVIEW").contains(state),BAD_PAGE);
    if("REVIEW_RULE".equals(command.get("choice").asText()) || "NEEDS_REVIEW".equals(state))
      db.sql("""
          update ouf_onboarding.csv_reference_decision set needs_review=true
          where tenant_id=:t and rule_id=:r and version=:v and choice='CONFIRM'
          """).param("t",actor.tenantId()).param("r",id(seen.get("ruleId").asText())).param("v",seen.get("ruleVersion").longValue()).update();
  }
}
