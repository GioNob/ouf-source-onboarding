package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Append-only snapshots, always read at the native practice version. */
record CsvMeaningHistory(JdbcClient db) {
  enum Outcome { SAVED, CONFIRMED, VERIFYING }
  enum State {
    UNCONFIRMED, DRAFT, VERIFYING, SETTLED;

    Outcome select(boolean complete,boolean changed) {
      return switch(this) {
        case UNCONFIRMED,DRAFT,SETTLED -> !complete?Outcome.SAVED:changed?Outcome.VERIFYING:Outcome.CONFIRMED;
        case VERIFYING -> throw RowModelArchive.stale();
      };
    }
  }

  record Snapshot(State state,JsonNode choices) {
    boolean settled() { return state==State.SETTLED; }
    Map<String,Object> summary(JsonNode offers) {
      return Map.of("total",offers.get("columns").size(),"confirmed",choices.size(),"settled",settled());
    }
  }

  record Plan(ObjectNode offers,ObjectNode basis,int origin,ObjectNode references) {
    Plan revision(ObjectNode next) { return new Plan(offers,next,origin,references); }
  }

  private static ObjectNode document(String text) {
    return parse(text.getBytes(StandardCharsets.UTF_8));
  }

  Snapshot snapshot(UUID practice,int revision,int version,Plan plan,boolean passed) {
    return db.sql("""
        select m.outcome,m.revision,m.choices,r.meaning_offers
          from ouf_onboarding.csv_meaning_command m
          join ouf_onboarding.csv_revision r using(practice_id,revision)
          where m.practice_id=:p and m.version<=:v order by m.version desc limit 1
        """).param("p",practice).param("v",version).query((r,i)->{
          var choices=document(r.getString("choices")).get("columns");
          var outcome=Outcome.valueOf(r.getString("outcome"));
          int selected=r.getInt("revision");
          if (selected!=revision) {
            var kept=RowCsvMeanings.carry(plan.offers(),choices,document(r.getString("meaning_offers")));
            // A new MCP origin needs confirmation. Only an automatic recheck of the same
            // complete selection can return to SETTLED, and only after its own PASS.
            if (selected<plan.origin() || kept.size()!=choices.size()) return new Snapshot(State.UNCONFIRMED,kept);
            choices=kept;
          }
          return new Snapshot(switch (outcome) {
            case SAVED -> State.DRAFT;
            case CONFIRMED,VERIFYING -> passed?State.SETTLED:State.VERIFYING;
          },choices);
        }).optional().orElseGet(()->new Snapshot(State.UNCONFIRMED,JSON.createArrayNode()));
  }

  static Map<String,Object> saved(int version,JsonNode offers,JsonNode choices,JsonNode warnings) {
    return Map.of("state","SAVED","version",version,"confirmed",choices.size(),"total",offers.get("columns").size(),
        "conflicts",RowCsvMeanings.conflicts(offers,choices,warnings));
  }

  void append(UUID practice,UUID challenge,int revision,int version,RowCsvMeanings.Command cmd,String digest,Outcome outcome) {
    var choices=JSON.createObjectNode();
    choices.set("columns",cmd.columns());
    if (db.sql("""
        insert into ouf_onboarding.csv_meaning_command(tenant_id,issuer,subject_id,command_key,request_hash,
          practice_id,challenge_id,from_revision,revision,version,outcome,choices)
        select tenant_id,issuer,subject_id,:key,:hash,practice_id,:c,:r,:next,:v,:outcome,:choices
          from ouf_onboarding.csv_practice where practice_id=:p on conflict do nothing
        """).param("p",practice).param("c",challenge).param("r",revision)
        .param("next",outcome==Outcome.VERIFYING?revision+1:revision).param("v",version)
        .param("key",cmd.key()).param("hash",digest).param("outcome",outcome.name())
        .param("choices",canonical(choices)).update()!=1) throw SourceApiConversation.conflict("IDEMPOTENCY_KEY_REUSE");
  }

  Optional<ObjectNode> change(UUID practice,int revision,Plan plan) {
    if (revision==plan.origin()) return Optional.empty();
    return db.sql("""
        select r.meaning_basis,m.choices,s.meaning_offers from ouf_onboarding.csv_meaning_command m
          join ouf_onboarding.csv_revision s using(practice_id,revision)
          join ouf_onboarding.csv_revision r on r.practice_id=m.practice_id and r.revision=:origin
          where m.practice_id=:p and m.revision between :origin and :r and m.outcome<>'SAVED'
          order by m.version desc limit 1
        """).param("p",practice).param("origin",plan.origin()).param("r",revision).query((r,i)->{
          var choices=document(r.getString(2)).get("columns");
          // Never describe a provisional exclusion as the person's previous selection.
          if (RowCsvMeanings.carry(plan.offers(),choices,document(r.getString(3))).size()!=choices.size()) return null;
          var result=JSON.createObjectNode().put("originRevision",plan.origin())
              .put("originBasisHash",hash(document(r.getString(1)))).put("revision",revision)
              .put("basisHash",hash(plan.basis()));
          result.set("basis",plan.basis());
          var columns=result.putArray("columns");
          for (var c:choices) columns.add(((ObjectNode)c).without("checked"));
          return result;
        }).optional();
  }

  /** The automatic recheck, when no complete selection of the person still holds. */
  Optional<ObjectNode> refresh(UUID practice,int revision,Plan plan) {
    if (revision==plan.origin()) return Optional.empty();
    return db.sql("""
        select meaning_basis,meaning_offers from ouf_onboarding.csv_revision where practice_id=:p and revision=:origin
        """).param("p",practice).param("origin",plan.origin()).query((r,i)->{
          var result=JSON.createObjectNode().put("originRevision",plan.origin())
              .put("originBasisHash",hash(document(r.getString(1)))).put("revision",revision)
              .put("basisHash",hash(plan.basis()));
          result.set("basis",plan.basis());
          retired(document(r.getString(2)),plan.offers(),result.putArray("retired"));
          return result;
        }).optional();
  }

  /**
   * The basis of an automatic recheck. A complete selection keeps its own while every choice still holds.
   * Otherwise the original proposal returns: the choices that still hold stay in the history and on the card.
   */
  ObjectNode standing(UUID practice,int revision,Plan plan) {
    if (revision==plan.origin() || change(practice,revision,plan).isPresent()) return plan.basis();
    return document(db.sql("select meaning_basis from ouf_onboarding.csv_revision where practice_id=:p and revision=:origin")
        .param("p",practice).param("origin",plan.origin()).query(String.class).single());
  }

  private static void retired(JsonNode before,JsonNode after,ArrayNode out) {
    for (var column:before.get("columns")) {
      int i=column.get("ordinal").intValue();
      var current=new HashSet<JsonNode>();
      for (var option:after.path("columns").path(i).path("options")) current.add(option.get("optionId"));
      var ids=JSON.createArrayNode();
      for (var option:column.get("options"))
        if (!current.contains(option.get("optionId"))) ids.add(option.get("optionId"));
      if (!ids.isEmpty()) out.addObject().put("ordinal",i).set("optionIds",ids);
    }
  }
}
