package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;

final class VisibilityStore {
  final JdbcClient db;
  VisibilityStore(JdbcClient db) { this.db=db; }

  Optional<VisibilityMachine> read(String tenant,String source,boolean lock) {
    return db.sql("select journal from ouf_onboarding.csv_visibility where tenant_id=:t and source_id=:s"
        +(lock?" for update":"")).param("t",tenant).param("s",source)
        .query((r,i)->new VisibilityMachine(tenant,source,parseFile(r.getString(1)))).optional();
  }

  // Bind the journal to the active receipt in the same database snapshot.
  Optional<VisibilityMachine> published(String tenant,String source,UUID practice) {
    return db.sql("select j.journal "+PUBLICATION+"""
        join ouf_onboarding.csv_visibility j on j.tenant_id=p.tenant_id and j.source_id=p.source_id
          and j.journal->'state'->>'bundleRef'=b.bundle_ref
        where p.tenant_id=:t and p.source_id=:s and p.practice_id=:p
        """+ACTIVE).param("t",tenant).param("s",source).param("p",practice)
        .query((r,i)->new VisibilityMachine(tenant,source,parseFile(r.getString(1)))).optional();
  }

  void ensure(String tenant,String source) {
    db.sql("insert into ouf_onboarding.csv_visibility(tenant_id,source_id) values(:t,:s) on conflict do nothing")
        .param("t",tenant).param("s",source).update();
  }

  void save(VisibilityMachine m) {
    // A command never cancels a worker already in flight, nor shortens a retry delay.
    db.sql("""
        update ouf_onboarding.csv_visibility set journal=cast(:j as jsonb),checked_at=null,
          due_at=case when attempts=0 then clock_timestamp() else due_at end
        where tenant_id=:t and source_id=:s
        """).param("t",m.tenant).param("s",m.source).param("j",canonical(m.log)).update();
    wake(m);
  }

  /** First in the queue: a comparison counts for 30 seconds, and hundreds of publications can be waiting for theirs. */
  void wake(VisibilityMachine m) {
    db.sql("""
        update ouf_onboarding.csv_execution x set renew_at=null,renew_failures=greatest(1,renew_failures)
        from ouf_onboarding.csv_practice p where p.practice_id=x.practice_id and p.source_id=:s
          and p.tenant_id=:t and x.phase='VISIBLE'
        """).param("t",m.tenant).param("s",m.source).update();
  }

  void history(VisibilityMachine m,String actor,String name,String kind,JsonNode before,JsonNode after,UUID request) {
    db.sql("""
        insert into ouf_onboarding.csv_visibility_history(tenant_id,source_id,actor,actor_name,kind,before_state,after_state,request_id)
        values(:t,:s,:a,:name,:k,cast(:b as jsonb),cast(:n as jsonb),:r)
        """).param("t",m.tenant).param("s",m.source).param("a",actor).param("name",name,java.sql.Types.VARCHAR).param("k",kind)
        .param("b",canonical(before==null?JSON.nullNode():before)).param("n",canonical(after))
        .param("r",request,java.sql.Types.OTHER).update();
  }

  /** Of the withdrawal w. Every version has the receipt of both recipients, checked again after a recovery. */
  static final String RECEIVED="""
      not exists(select from ouf_onboarding.row_mapping_withdrawal_outbox o
        join ouf_onboarding.row_control_delivery r on r.event_id=o.event_id
        left join ouf_onboarding.csv_withdrawal_check t on t.event_id=o.event_id
        where o.source_id=w.source_id and o.tenant_id=w.tenant_id
          and (r.state<>'ACK' or t.event_id is not null and t.epoch is distinct from :epoch))
      """;
  static final String PUBLICATION="""
      from ouf_onboarding.csv_practice p
      join ouf_onboarding.csv_execution x on x.practice_id=p.practice_id
      join ouf_onboarding.row_mapping_bundle b on b.publication_id=x.publication_id
        and b.tenant_id=p.tenant_id and b.source_id=p.source_id
      join ouf_onboarding.approval_decision d on d.challenge_id=x.challenge_id and d.decision='APPROVE'
        and d.actor_subject=p.subject_id and d.onboarding_version_id=p.practice_id
      join ouf_onboarding.source s on s.source_id=p.source_id
      join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.practice_id
      join ouf_onboarding.published_configuration c on c.publication_id=x.publication_id
      """;
  static final String ACTIVE="""
      and x.phase='VISIBLE' and x.incident is null and s.status<>'DISABLED' and c.active and v.state='ACTIVE'
      and not exists(select from ouf_onboarding.row_mapping_withdrawal_outbox where scope=b.bundle_ref)
      and not exists(select from ouf_authorization.row_iam_revocation r where r.tenant_id=p.tenant_id and r.source_id=p.source_id
        and r.closes)
      and not exists(select from ouf_onboarding.row_control_event e where e.tenant_id=p.tenant_id
        and e.source_id=p.source_id and e.bundle_ref=b.bundle_ref and not e.allowed)
      """;
}
