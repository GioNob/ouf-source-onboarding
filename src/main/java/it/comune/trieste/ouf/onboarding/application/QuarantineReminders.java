package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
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
  private final Optional<RowControlGateway> gateway;
  QuarantineReminders(JdbcClient db,RowCsvPractice csv) { this(db,csv,Optional.empty()); }

  @org.springframework.beans.factory.annotation.Autowired
  QuarantineReminders(JdbcClient db,RowCsvPractice csv,Optional<RowControlGateway> gateway) {
    this.gateway=gateway;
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
  static Map<String,Long> totals(List<Group> items) {
    var counts=new LinkedHashMap<String,Long>();
    for(var item:items) counts.merge(item.source(),item.count(),Math::addExact);
    return Collections.unmodifiableMap(counts);
  }
  public record Notice(UUID id,String month,String delivery,List<Group> items,boolean partial,long retryAfter) {
    @com.fasterxml.jackson.annotation.JsonProperty public Map<String,Long> totals() { return QuarantineReminders.totals(items); }
  }
  record Summary(List<Group> items,boolean partial,long retryAfter) {}
  record Publication(Recipient owner,String source,UUID practice,JsonNode head) {}

  // Owners return one aggregate per reason. Never forward a free-form reason or a row.
  static Summary summary(String source,boolean udp,JsonNode reply) {
    String contract=udp?"ouf.lot-quarantine.v1":"ouf.ingestion-quarantine-summary.v1";
    var groups=reply.path(udp?"groups":"items");
    boolean partial=reply.path("partial").asBoolean();
    require(contract.equals(reply.path("contract").textValue()) && groups.isArray()
        && (udp?!reply.has("partial"):reply.path("partial").isBoolean()
            && (partial?"REDACTED":"AUTHORIZED").equals(reply.path("authorization").textValue())),"QUARANTINE_REPLY");
    var reasons=new TreeMap<String,Group>();
    String label=udp?"Righe ferme in UDP":"Righe ferme in Ingestion";
    for(var item:groups) {
      String code=item.path(udp?"reason":"reasonCode").textValue();
      var count=item.path("count");
      require(source.equals(item.path("sourceId").textValue()) && code!=null && !code.isBlank()
          && count.isIntegralNumber() && count.canConvertToLong() && count.longValue()>0,"QUARANTINE_GROUP");
      Instant since=Instant.parse(item.required("oldestAt").asText());
      var group=new Group(source,label,count.longValue(),since.toString(),List.of());
      var previous=reasons.putIfAbsent(code,group);
      require(previous==null || previous.equals(group),"QUARANTINE_DUPLICATE");
    }
    if(reasons.isEmpty()) return new Summary(List.of(),partial,0);
    long total=0;
    Instant since=Instant.MAX;
    for(var group:reasons.values()) {
      total=Math.addExact(total,group.count());
      var date=Instant.parse(group.since());
      if(date.isBefore(since)) since=date;
    }
    return new Summary(List.of(new Group(source,label,total,since.toString(),List.of())),partial,0);
  }

  private static final String PUBLICATIONS="""
      select p.tenant_id,p.issuer,p.subject_id,p.source_id,p.practice_id,
             case when x.phase='VISIBLE' then x.visible_head end
      from ouf_onboarding.csv_practice p
      join ouf_onboarding.csv_execution x using(practice_id)
      join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.practice_id and v.source_id=p.source_id
      join ouf_onboarding.source s on s.source_id=p.source_id and s.owner_ref=p.subject_id and s.status<>'DISABLED'
      join ouf_onboarding.managed_file_asset a on a.asset_id=p.asset_id and a.status='PROFILED'
        and a.uploaded_by=p.subject_id and a.tenant_id=p.tenant_id
      join ouf_onboarding.published_configuration c on c.publication_id=x.publication_id and c.active
        and c.source_id=p.source_id and c.onboarding_version_id=p.practice_id
      where v.state='ACTIVE' and coalesce(x.incident,'') not in ('SUPERSEDED','BASE_CHANGED')
        and not exists(select from ouf_onboarding.row_mapping_withdrawal_outbox w
          where w.tenant_id=p.tenant_id and w.source_id=p.source_id)
        and not exists(select from ouf_authorization.row_iam_revocation r
          where r.tenant_id=p.tenant_id and r.source_id=p.source_id and r.closes)
      """;

  private List<Publication> publications(Recipient owner) {
    var sql=db.sql(PUBLICATIONS+(owner==null?"""
        and not exists(select from ouf_onboarding.quarantine_reminder r
          where (r.tenant_id,r.issuer,r.subject_id,r.period)=(p.tenant_id,p.issuer,p.subject_id,%s))
        """.formatted(PERIOD):" and p.tenant_id=? and p.issuer=? and p.subject_id=?")
        +" order by p.tenant_id,p.issuer,p.subject_id,p.source_id,p.practice_id");
    if(owner!=null) sql=sql.param(owner.tenant()).param(owner.issuer()).param(owner.subject());
    return sql.query((r,i)->new Publication(new Recipient(r.getString(1),r.getString(2),r.getString(3)),
        r.getString(4),r.getObject(5,UUID.class),r.getString(6)==null?null:head(r.getString(6)))).list();
  }

  /** One unreadable head makes its own source partial. It never stops the reminders of the others. */
  private static JsonNode head(String raw) {
    try { return RowCsvGrant.headQuery(parseFile(raw)); }
    catch(IllegalArgumentException | IllegalStateException unreadable) {
      return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
    }
  }

  Summary owners(List<Publication> publications) {
    var items=new ArrayList<Group>();
    boolean partial=false;
    long retry=0;
    var sources=new HashSet<String>();
    var partitions=new HashSet<List<String>>();
    for(var p:publications) for(boolean udp:List.of(false,true)) {
      // Ingestion is source-wide, even when the first load has yet to reach UDP.
      if(udp) {
        if(p.head()!=null && p.head().isMissingNode()) { partial=true; continue; }
        if(p.head()==null || !partitions.add(List.of(p.source(),p.head().at("/scope/typeCode").asText(),
            p.head().path("partitionKey").asText()))) continue;
      } else if(!sources.add(p.source())) continue;
      try {
        var query=udp?(ObjectNode)p.head():JSON.createObjectNode().put("sourceId",p.source());
        var result=gateway.orElseThrow(SecurityException::new).quarantines(p.owner().tenant(),p.source(),udp,query);
        items.addAll(result.items());
        partial|=result.partial();
      } catch(DomainFailure failure) {
        partial=true;
        if(Boolean.TRUE.equals(failure.properties().get("retryable")))
          retry=Math.max(retry,((Number)failure.properties().getOrDefault("retryAfter",5)).longValue());
      } catch(SourceApiFetchPort.Failure failure) {
        partial=true;
        if(failure.transientFailure()) retry=Math.max(retry,failure.retryAfter()==null?5:Math.max(5,failure.retryAfter().toSeconds()));
      } catch(SecurityException denied) {
        partial=true;
      }
    }
    return new Summary(List.copyOf(items),partial,retry);
  }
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
    int added=db.sql("""
        insert into ouf_onboarding.quarantine_reminder(tenant_id,issuer,subject_id,period)
        select distinct q.tenant_id,q.issuer,q.subject_id,%s from ouf_onboarding.csv_quarantine_open q
        where not exists(select from ouf_onboarding.quarantine_reminder r
          where (r.tenant_id,r.issuer,r.subject_id,r.period)=(q.tenant_id,q.issuer,q.subject_id,%s))
        order by 1,2,3 limit 512 on conflict do nothing
        """.formatted(PERIOD,PERIOD)).update();
    if(added==512 || gateway.isEmpty()) return added;
    var candidates=new LinkedHashMap<Recipient,List<Publication>>();
    for(var p:publications(null)) candidates.computeIfAbsent(p.owner(),k->new ArrayList<>()).add(p);
    for(var entry:candidates.entrySet()) {
      var result=owners(entry.getValue());
      if(result.items().isEmpty() && result.retryAfter()==0) continue;
      var owner=entry.getKey();
      added+=db.sql("""
          insert into ouf_onboarding.quarantine_reminder(tenant_id,issuer,subject_id,period)
          values(?,?,?,%s) on conflict do nothing
          """.formatted(PERIOD)).param(owner.tenant()).param(owner.issuer()).param(owner.subject()).update();
      if(added==512) break;
    }
    return added;
  }

  List<Group> current(PrincipalContext actor) {
    var result=collect(actor);
    if(result.retryAfter()>0) throw new QuarantineChannel.Unavailable(QuarantineChannel.Dependency.SUMMARY,result.retryAfter());
    if(result.partial()) throw new IllegalStateException("QUARANTINE_PARTIAL");
    return result.items();
  }

  private Summary collect(PrincipalContext actor) {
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
    var visible=new ArrayList<Publication>();
    for(var p:publications(owner)) {
      try { csv.requireReminderAccess(actor,p.practice(),p.source()); }
      catch(SecurityException denied) { continue; }
      visible.add(p);
    }
    var remote=owners(visible);
    // A replacement or revocation during either read invalidates the combined snapshot.
    if(!visible.isEmpty() && !publications(owner).containsAll(visible)) return new Summary(List.of(),true,5);
    for(var p:visible) csv.requireReminderAccess(actor,p.practice(),p.source());
    for(var entry:allowed) csv.requireReminderAccess(actor,entry.practice(),entry.source());
    var items=new ArrayList<>(groups(allowed));
    items.addAll(remote.items());
    items.sort(Comparator.comparing(Group::source));
    return new Summary(List.copyOf(items),remote.partial(),remote.retryAfter());
  }

  /** Publish once even on concurrent page opens. Available does not imply read or delivered externally. */
  public Notice page(PrincipalContext actor) {
    var result=collect(actor);
    if (result.items().isEmpty() && !result.partial()) throw new SecurityException();
    var owner=Recipient.of(actor);
    return db.sql("""
        insert into ouf_onboarding.quarantine_reminder as r(tenant_id,issuer,subject_id,period,ths_at)
        values(?,?,?,%s,clock_timestamp())
        on conflict(tenant_id,issuer,subject_id,period) do update set ths_at=coalesce(r.ths_at,excluded.ths_at)
        returning notice_id,period,state
        """.formatted(PERIOD)).param(owner.tenant()).param(owner.issuer()).param(owner.subject())
        .query((r,i)->new Notice(r.getObject(1,UUID.class),YearMonth.from(r.getObject(2,LocalDate.class)).toString(),
            r.getString(3),result.items(),result.partial(),result.retryAfter())).single();
  }
}
