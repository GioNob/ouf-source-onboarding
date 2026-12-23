package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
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

  record Plan(ObjectNode offers,ObjectNode basis,int origin) {}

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
          if (r.getInt("revision")!=revision)
            return new Snapshot(State.UNCONFIRMED,RowCsvMeanings.carry(plan.offers(),choices,document(r.getString("meaning_offers"))));
          return new Snapshot(switch (Outcome.valueOf(r.getString("outcome"))) {
            case SAVED -> State.DRAFT;
            case CONFIRMED -> passed?State.SETTLED:State.UNCONFIRMED;
            case VERIFYING -> passed?State.SETTLED:State.VERIFYING;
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
    return db.sql("""
        select r.meaning_basis,m.choices from ouf_onboarding.csv_meaning_command m
          join ouf_onboarding.csv_revision r on r.practice_id=m.practice_id and r.revision=:origin
          where m.practice_id=:p and m.revision=:r and m.outcome='VERIFYING'
        """).param("p",practice).param("origin",plan.origin()).param("r",revision).query((r,i)->{
          var result=JSON.createObjectNode().put("originRevision",plan.origin())
              .put("originBasisHash",hash(document(r.getString(1)))).put("revision",revision)
              .put("basisHash",hash(plan.basis()));
          result.set("basis",plan.basis());
          var columns=result.putArray("columns");
          for (var c:document(r.getString(2)).get("columns")) columns.add(((ObjectNode)c).without("checked"));
          return result;
        }).optional();
  }
}
