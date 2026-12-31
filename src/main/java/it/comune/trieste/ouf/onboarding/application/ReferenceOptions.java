package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.time.*;
import static it.comune.trieste.ouf.onboarding.application.ReferenceBindingV1.*;
import static it.comune.trieste.ouf.onboarding.application.CsvHuman.fields;
import static it.comune.trieste.ouf.onboarding.application.CsvHuman.id;
import it.comune.trieste.ouf.onboarding.application.ReferenceReview.Card;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Opaque selections. The browser never supplies a binding, a target or a mapping. */
final class ReferenceOptions {
  private final JdbcClient db;
  private final Card card;
  final String owner;
  private OffsetDateTime firstExpiry;

  OffsetDateTime firstExpiry() { return firstExpiry; }
  static final String INVALID="REFERENCE_CHOICE_INVALID", STALE="REFERENCE_CURSOR_STALE";

  ReferenceOptions(JdbcClient db,Card card,CsvHuman.Reviewer human) {
    this.db=db;
    this.card=card;
    owner=owner(human);
  }

  static String owner(CsvHuman.Reviewer human) {
    return hash(JSON.createArrayNode().add(ReferenceDelivery.proof(human.actor())).add(human.client()));
  }

  static void validateOption(Card card,ObjectNode option) {
    var c=option.path("candidate");
    var def=option.path("definition");
    boolean from="OUTBOUND".equals(c.get("direction").asText());
    require("ReferenceDefinitionV1".equals(def.path("contract").asText()) &&
        card.model().at("/plan/roots/record").equals(def.get(from?"domain":"range"))
        && c.get("targetType").equals(def.get(from?"range":"domain"))
        && c.get("relation").equals(def.get("iri")) && c.get("inverse").equals(def.get("inverseIri")),DEFINITION);
    if(c.hasNonNull("definitionId"))
      require(c.get("definitionId").equals(def.get("definitionId")) && c.get("definitionVersion").equals(def.get("version")),DEFINITION);
    boolean precise=false;
    for(var name:c.path("profileIds"))
      precise|=profile(def,name.textValue(),c.path("from").size()).path("precise").booleanValue();
    option.put("precise",precise);
  }

  private static String shortLabel(String value,int limit) {
    return value.codePointCount(0,value.length())<=limit?value:value.substring(0,value.offsetByCodePoints(0,limit-1))+"…";
  }

  private String fingerprint(JsonNode option) {
    return hash(JSON.createArrayNode().add(card.config()).add(card.version()).add(card.revision()).add(option));
  }

  ObjectNode offer(ObjectNode option,ReferenceReview.Head prior) {
    var rule=id(option.path("ruleId").textValue());
    option.put("head",prior==null?null:prior.decision().toString()).put("version",prior==null?0:prior.version());
    var uuid=db.sql("""
        insert into ouf_onboarding.csv_reference_option
          (option_id,practice_id,rule_id,owner_hash,card_version,revision,configuration_hash,fingerprint,choice,expires_at)
        values(?,?,?,?,?,?,?,?,?,clock_timestamp()+interval '15 minutes')
        on conflict(practice_id,rule_id,owner_hash,fingerprint) do update set expires_at=excluded.expires_at
        returning option_id,expires_at
        """).param(UUID.randomUUID()).param(card.id()).param(rule).param(owner).param(card.version()).param(card.revision())
        .param(card.config()).param(fingerprint(option)).param(canonical(option)).query((r,i)->{
          var expiry=r.getObject(2,OffsetDateTime.class);
          if(firstExpiry==null || expiry.isBefore(firstExpiry)) firstExpiry=expiry;
          return r.getObject(1,UUID.class);
        }).single();
    var c=option.get("candidate");
    String prefix="HUMAN_MAPPING".equals(c.path("evidence").asText())?"Questa colonna rimanda a un altro elenco · ":"";
    int half=(157-prefix.length())/2;
    String label=option.has("withdrawal")?"Revoca la regola":prefix+shortLabel(c.path("label").asText(),half)
        +" · "+shortLabel(option.at("/offer/label").asText(),half);
    var result=JSON.createObjectNode().put("optionId",uuid.toString()).put("label",label)
        .put("direction",c.get("direction").asText()).put("requiresPublication",c.hasNonNull("draft"))
        .put("precise",option.get("precise").booleanValue());
    result.set("ordinals",option.required("ordinals"));
    result.set("profiles",c.get("profileIds"));
    return result;
  }

  ObjectNode selected(JsonNode selector,boolean prepare) {
    return selected(selector,prepare,false);
  }

  ObjectNode selected(JsonNode selector,boolean prepare,boolean resuming) {
    if(prepare) {
      fields(selector,"contract","commandKey","expectedVersion","revision","ruleId","optionId");
      id(selector.get("commandKey").textValue());
    } else fields(selector,"contract","expectedVersion","revision","ruleId","optionId","profileId","separator",
        "placeholders","visibility","precisionConfirmed");
    require((prepare?"ReferencePrepareV1":"ReferenceLocalPreviewV1").equals(selector.path("contract").textValue()),BAD);
    require(CsvHuman.number(selector.get("expectedVersion"),1,CsvHuman.MAX)==card.version()
        && CsvHuman.number(selector.get("revision"),1,Integer.MAX_VALUE)==card.revision(),CHANGED);
    var result=db.sql("""
        select choice,fingerprint,expires_at>clock_timestamp() from ouf_onboarding.csv_reference_option
        where option_id=? and practice_id=? and rule_id=? and owner_hash=? and card_version=? and revision=? and configuration_hash=?
        """).param(id(selector.get("optionId").textValue())).param(card.id()).param(id(selector.get("ruleId").textValue()))
        .param(owner).param(card.version()).param(card.revision()).param(card.config()).query((r,i)->{
          require(resuming || r.getBoolean(3),"REFERENCE_PREVIEW_EXPIRED");
          var option=parseFile(r.getString(1));
          require(fingerprint(option).equals(r.getString(2)),CHANGED);
          return option;
        }).optional().orElseThrow(()->new IllegalArgumentException(CHANGED));
    if(!prepare) {
      boolean allowed=false;
      for(var p:result.at("/candidate/profileIds")) allowed|=p.equals(selector.get("profileId"));
      require(allowed,INVALID);
    }
    return result;
  }

  static ObjectNode binding(Card card,JsonNode option,JsonNode selector,JsonNode definition) {
    var c=option.path("candidate");
    var spec=JSON.createObjectNode().put("direction",c.path("direction").asText()).put("definitionHash",hash(definition));
    spec.set("definitionId",definition.required("definitionId"));
    spec.set("definitionVersion",definition.required("version"));
    for(var k:List.of("profileId","separator","placeholders","visibility","precisionConfirmed")) spec.set(k,selector.required(k));
    spec.putObject("target").put("sourceId",option.at("/offer/sourceId").asText()).set("type",c.get("targetType"));
    var parts=spec.putArray("components");
    for(int i=0;i<c.path("from").size();i++) {
      var part=parts.addObject();
      part.set("from",c.get("from").get(i));
      part.set("to",c.get("to").get(i));
    }
    var b=ReferenceReview.resolve(card,id(option.get("ruleId").textValue()),spec,option.path("version").longValue());
    validate(b,definition);
    return b;
  }

  private String cursor(String projection,int question,int option) {
    var token=UUID.randomUUID();
    db.sql("insert into ouf_onboarding.csv_reference_cursor values(?,?,?,?,?,?,clock_timestamp()+interval '15 minutes')")
        .param(token).param(owner).param(card.id()).param(projection).param(question).param(option).update();
    return token.toString();
  }

  ObjectNode page(ObjectNode doc,String token) {
    String projection=hash(doc);
    int q=0,o=0;
    if(token!=null) {
      require(token.length()<=512,STALE);
      var offsets=db.sql("""
          select question_offset,option_offset from ouf_onboarding.csv_reference_cursor
          where token::text=? and owner_hash=? and practice_id=? and projection=? and expires_at>clock_timestamp()
          """).param(token).param(owner).param(card.id()).param(projection)
          .query((r,i)->new int[]{r.getInt(1),r.getInt(2)}).optional().orElseThrow(()->new IllegalArgumentException(STALE));
      q=offsets[0];
      o=offsets[1];
    }
    var all=doc.get("items");
    var items=doc.putArray("items");
    int end=Math.min(all.size(),q+(o==0?25:1));
    for(int i=q;i<end;i++) {
      var item=(ObjectNode)all.get(i);
      var choices=item.get("options");
      var shown=item.putArray("options");
      for(int j=o;j<Math.min(choices.size(),o+25);j++) shown.add(choices.get(j));
      if(o+25<choices.size()) item.put("nextCursor",cursor(projection,i,o+25));
      items.add(item);
    }
    if(o==0 && end<all.size()) doc.put("nextCursor",cursor(projection,end,0));
    return doc;
  }
}
