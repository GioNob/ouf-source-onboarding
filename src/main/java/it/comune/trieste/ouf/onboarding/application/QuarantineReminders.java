package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.time.*;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** A single monthly envelope per identity. No credentials, cells or permission snapshots in the queue. */
@Service
@ConditionalOnProperty(name={"ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},havingValue="true")
public class QuarantineReminders {
  static final String PAGE="/trusted-human/onboarding/recoveries/#reminders";
  static final String PERIOD="date_trunc('month',statement_timestamp() at time zone 'Europe/Rome')::date";
  private final JdbcClient db;
  private final RowCsvPractice csv;

  QuarantineReminders(JdbcClient db,RowCsvPractice csv) {
    this.db=db;
    this.csv=csv;
  }

  public record Recipient(String tenant,String issuer,String subject) {
    static Recipient of(PrincipalContext actor) {
      if (actor.actorType()!=PrincipalContext.ActorType.HUMAN || !actor.scopes().contains(RowModelService.REVIEW))
        throw new SecurityException();
      return new Recipient(actor.tenantId(),actor.issuer(),actor.subjectId());
    }
  }
  public record Group(String source,String reason,long count,String since,List<String> links) {}
  public record Notice(UUID id,String month,String delivery,List<Group> items) {}
  record Entry(String source,UUID practice,UUID challenge,boolean refused,Instant since,int held,String reasons) {}
  private record Key(String source,RowCsvRows.Code reason) {}
  private static final class Total {
    long count;
    Instant since;
    final Set<String> links=new LinkedHashSet<>();
  }

  /** A closed projection. Neither a database label nor the text of a refusal may enter a message. */
  static List<Group> groups(List<Entry> rows) {
    var totals=new LinkedHashMap<Key,Total>();
    for (var entry:rows) {
      var counts=new EnumMap<RowCsvRows.Code,Integer>(RowCsvRows.Code.class);
      JsonNode reasons;
      try { reasons=RowJson.JSON.readTree(entry.reasons()); }
      catch (java.io.IOException bad) { throw new IllegalStateException("INVALID_QUARANTINE_COUNTS"); }
      if (entry.refused()) {
        if (!reasons.isArray()) throw new IllegalStateException();
        for (var item:reasons) {
          var code=RowCsvRows.Code.valueOf(item.required("code").asText());
          if (!code.held || counts.put(code,positive(item.required("count")))!=null) throw new IllegalStateException();
        }
      } else {
        for (var code:RowCsvRows.Code.values())
          if (code.held && reasons.has(code.id)) counts.put(code,positive(reasons.get(code.id)));
      }
      if (entry.held()<=0 || counts.values().stream().mapToLong(Integer::longValue).sum()!=entry.held())
        throw new IllegalStateException("INVALID_QUARANTINE_COUNTS");
      for (var pair:counts.entrySet()) {
        var total=totals.computeIfAbsent(new Key(entry.source(),pair.getKey()),unused->new Total());
        total.count+=pair.getValue();
        if (total.since==null || entry.since().isBefore(total.since)) total.since=entry.since();
        if (entry.refused()) total.links.add("/trusted-human/onboarding/?practice="+entry.practice());
        else if (entry.challenge()!=null) total.links.add("/trusted-human/onboarding/?challenge="+entry.challenge());
      }
    }
    return totals.entrySet().stream().map(e->new Group(e.getKey().source(),e.getKey().reason().text,
        e.getValue().count,e.getValue().since.toString(),List.copyOf(e.getValue().links))).toList();
  }

  private static int positive(JsonNode value) {
    if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue()<=0) throw new IllegalStateException();
    return value.intValue();
  }

  /** Discover candidates even if nobody logs in. No notification is disclosed by this operation. */
  int enqueue() {
    return db.sql("""
        insert into ouf_onboarding.quarantine_reminder(tenant_id,issuer,subject_id,period)
        select distinct q.tenant_id,q.issuer,q.subject_id,%s from ouf_onboarding.csv_quarantine_open q
        where not exists(select from ouf_onboarding.quarantine_reminder r
          where (r.tenant_id,r.issuer,r.subject_id,r.period)=(q.tenant_id,q.issuer,q.subject_id,%s))
        order by 1,2,3 limit 512 on conflict do nothing
        """.formatted(PERIOD,PERIOD)).update();
  }

  List<Group> current(PrincipalContext actor) {
    var owner=Recipient.of(actor);
    var candidates=db.sql("""
        select source_id,practice_id,challenge_id,refused,since,held,reasons::text
        from ouf_onboarding.csv_quarantine_open where tenant_id=? and issuer=? and subject_id=?
        order by source_id,practice_id
        """).param(owner.tenant()).param(owner.issuer()).param(owner.subject())
        .query((r,i)->new Entry(r.getString(1),r.getObject(2,UUID.class),r.getObject(3,UUID.class),
            r.getBoolean(4),r.getTimestamp(5).toInstant(),r.getInt(6),r.getString(7))).list();
    var allowed=new ArrayList<Entry>();
    for (var entry:candidates) {
      try { csv.requireReminderAccess(actor,entry.practice(),entry.source()); }
      catch (SecurityException denied) { continue; }
      allowed.add(entry);
    }
    return groups(allowed);
  }

  /** Publish once even on concurrent page opens. Available does not imply read or delivered externally. */
  public Notice page(PrincipalContext actor) {
    var items=current(actor);
    if (items.isEmpty()) throw new SecurityException();
    var owner=Recipient.of(actor);
    return db.sql("""
        insert into ouf_onboarding.quarantine_reminder as r(tenant_id,issuer,subject_id,period,ths_at)
        values(?,?,?,%s,clock_timestamp())
        on conflict(tenant_id,issuer,subject_id,period) do update set ths_at=coalesce(r.ths_at,excluded.ths_at)
        returning notice_id,period,state
        """.formatted(PERIOD)).param(owner.tenant()).param(owner.issuer()).param(owner.subject())
        .query((r,i)->new Notice(r.getObject(1,UUID.class),YearMonth.from(r.getObject(2,LocalDate.class)).toString(),
            r.getString(3),items)).single();
  }
}
