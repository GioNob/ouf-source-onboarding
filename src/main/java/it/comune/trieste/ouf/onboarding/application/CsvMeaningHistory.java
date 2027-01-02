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

    /** Published revision of each official list among the offers. */
    Map<String,String> vocabularies() {
      var kind="VOCABULARY:";
      var revisions=new TreeMap<String,String>();
      references.properties().forEach(e->{
        var reference=e.getValue().asText();
        if (reference.startsWith(kind)) revisions.put(e.getKey(),reference.substring(kind.length()));
      });
      return revisions;
    }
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
          // A choice refused after this selection is to be made again. The others remain.
          var refused=refused(practice,selected,revision);
          if (!refused.isEmpty()) {
            var kept=JSON.createArrayNode();
            for (var c:choices) if (!refused.containsKey(c.get("ordinal").intValue())) kept.add(c);
            return new Snapshot(State.UNCONFIRMED,kept);
          }
          return new Snapshot(switch (outcome) {
            case SAVED -> State.DRAFT;
            case CONFIRMED,VERIFYING -> passed?State.SETTLED:State.VERIFYING;
          },choices);
        }).optional().orElseGet(()->new Snapshot(State.UNCONFIRMED,JSON.createArrayNode()));
  }

  /** Omission from a partial snapshot or a failed carry is not permission to reopen discovery. */
  JsonNode discoveryChoice(UUID practice,int version,int ordinal,Snapshot snapshot) {
    for(var choice:snapshot.choices()) if(choice.path("ordinal").asInt(-1)==ordinal) return choice;
    return db.sql("""
        select item::text from ouf_onboarding.csv_meaning_command m
        cross join lateral jsonb_array_elements(m.choices::jsonb->'columns') as c(item)
        where m.practice_id=:p and m.version<=:v and (item->>'ordinal')::integer=:o
        order by m.version desc limit 1
        """).param("p",practice).param("v",version).param("o",ordinal)
        .query(String.class).optional().map(CsvMeaningHistory::document)
        .filter(c->!c.path("open").asBoolean()).orElse(null);
  }

  static Map<String,Object> saved(int version,JsonNode basis,JsonNode offers,JsonNode choices,JsonNode warnings) {
    var reply=new HashMap<>(RowCsvMeanings.Conflict.report(RowCsvMeanings.conflicts(basis,offers,choices,warnings)));
    reply.putAll(Map.of("state","SAVED","version",version,"confirmed",choices.size(),"total",offers.get("columns").size()));
    return reply;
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
            and not exists(select from ouf_onboarding.csv_meaning_refusal x
              where x.practice_id=m.practice_id and m.version=any(x.commands))
          order by m.version desc limit 1
        """).param("p",practice).param("origin",plan.origin()).param("r",revision).query((r,i)->{
          return change(plan,revision,document(r.getString(1)),document(r.getString(2)).get("columns"),document(r.getString(3)));
        }).optional();
  }

  static ObjectNode change(Plan plan,int revision,JsonNode original,JsonNode choices,JsonNode previous) {
    // Never describe a provisional exclusion as the person's previous selection.
    if (RowCsvMeanings.carry(plan.offers(),choices,previous).size()!=choices.size()) return null;
    var result=JSON.createObjectNode().put("originRevision",plan.origin())
        .put("originBasisHash",hash(original)).put("revision",revision).put("basisHash",hash(plan.basis()));
    result.set("basis",plan.basis());
    var columns=result.putArray("columns");
    for (var c:choices) columns.add(((ObjectNode)c).without("checked"));
    return result;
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

  /** A definitive answer about the content of a selection. The fields are the columns it names, if any. */
  record Refusal(String reason,Set<String> fields) {}

  /** The verified content to which the practice returns, and the choices that did not succeed. */
  record Return(String reason,ObjectNode basis,ArrayNode columns,List<Integer> commands) {}

  /**
   * Empty when this revision carries no selection of the person, or when nothing verified is left to return to.
   * Each return retires at least one selection, so the returns are finite.
   */
  Optional<Return> previous(UUID practice,int revision,Plan plan,Refusal refusal) {
    var current=change(practice,revision,plan);
    if (current.isEmpty()) return Optional.empty();
    record Selection(int version,JsonNode choices,ObjectNode offers,ObjectNode basis) {}
    var past=db.sql("""
        select m.version,m.choices,s.meaning_offers,s.meaning_basis from ouf_onboarding.csv_meaning_command m
          join ouf_onboarding.csv_revision s using(practice_id,revision)
          where m.practice_id=:p and m.revision between :origin and :r and m.outcome<>'SAVED'
            and not exists(select from ouf_onboarding.csv_meaning_refusal x
              where x.practice_id=m.practice_id and m.version=any(x.commands))
          order by m.version desc
        """).param("p",practice).param("origin",plan.origin()).param("r",revision)
        .query((r,i)->new Selection(r.getInt(1),document(r.getString(2)).get("columns"),document(r.getString(3)),
            document(r.getString(4)))).list();
    var refused=past.getFirst().choices();
    var commands=new ArrayList<Integer>();
    ObjectNode basis=null;
    for (var selection:past) {
      if (selection.choices().equals(refused) || same(selection.basis(),plan.basis())) commands.add(selection.version());
      else {
        // The reads of this practice describe the latest selection that still holds, or the original proposal.
        if (RowCsvMeanings.carry(plan.offers(),selection.choices(),selection.offers()).size()==selection.choices().size())
          basis=selection.basis();
        break;
      }
    }
    if (basis==null) basis=document(db.sql("select meaning_basis from ouf_onboarding.csv_revision where practice_id=:p and revision=:origin")
        .param("p",practice).param("origin",plan.origin()).query(String.class).single());
    basis=RowCsvMeanings.provisional(basis,plan.offers(),revision+1);
    if (same(basis,plan.basis())) return Optional.empty();
    var changed=changed(plan.basis(),basis,refused,Set.of());
    var named=changed(plan.basis(),basis,refused,refusal.fields());
    if (changed.isEmpty()) return Optional.empty();
    return Optional.of(new Return(refusal.reason(),basis,named.isEmpty()?changed:named,commands));
  }

  private static boolean same(ObjectNode a,ObjectNode b) {
    return a.deepCopy().without("revision").equals(b.deepCopy().without("revision"));
  }

  // The previous content was verified, so only the choices that differ from it can have failed.
  private static ArrayNode changed(JsonNode refused,JsonNode verified,JsonNode choices,Set<String> fields) {
    var before=RowModel.index(verified.at("/plan/leaves"),"field");
    var after=RowModel.index(refused.at("/plan/leaves"),"field");
    var out=JSON.createArrayNode();
    for (var c:choices) {
      var field=refused.at("/source/projection/header").get(c.get("ordinal").intValue()).asText();
      if (!before.get(field).equals(after.get(field)) && (fields.isEmpty() || fields.contains(field))) out.add(c);
    }
    return out;
  }

  void refuse(UUID practice,int revision,Return back) {
    var columns=JSON.createObjectNode();
    columns.set("columns",back.columns());
    if (db.sql("""
        insert into ouf_onboarding.csv_meaning_refusal(practice_id,revision,reason,columns,commands)
        values(:p,:r,:reason,:columns,cast(:commands as integer[])) on conflict do nothing
        """).param("p",practice).param("r",revision).param("reason",back.reason()).param("columns",canonical(columns))
        .param("commands",back.commands().stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(",","{","}")))
        .update()!=1) throw RowModelArchive.stale();
  }

  /** The choices refused from this revision on, by position. */
  private Map<Integer,JsonNode> refused(UUID practice,int from,int revision) {
    var out=new TreeMap<Integer,JsonNode>();
    db.sql("""
        select reason,columns from ouf_onboarding.csv_meaning_refusal
          where practice_id=:p and revision between :from and :r order by revision
        """).param("p",practice).param("from",from).param("r",revision).query((r,i)->{
          for (var c:document(r.getString(2)).get("columns")) {
            var mark=JSON.createObjectNode().put("reason",r.getString(1));
            mark.set("choice",((ObjectNode)c).deepCopy().without("ordinal"));
            out.put(c.get("ordinal").intValue(),mark);
          }
          return true;
        }).list();
    return out;
  }

  /** Marks last until the next complete selection. A draft does not remove them. */
  Map<Integer,JsonNode> marks(UUID practice,int revision) {
    int from=db.sql("""
        select coalesce(max(revision),0) from ouf_onboarding.csv_meaning_command
          where practice_id=:p and revision<=:r and outcome<>'SAVED'
        """).param("p",practice).param("r",revision).query(Integer.class).single();
    return refused(practice,from,revision);
  }
}
