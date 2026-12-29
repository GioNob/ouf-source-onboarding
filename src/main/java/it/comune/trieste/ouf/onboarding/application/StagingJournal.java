package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Only unregistered objects. Registered originals remain under their normal custody policy. */
@Service
final class StagingJournal {
  private final JdbcTemplate db;
  private final TransactionTemplate independent;
  private static final long[] DELAYS={5,15,60,300,900};

  StagingJournal(JdbcTemplate db,TransactionTemplate tx) {
    this.db=db;
    independent=new TransactionTemplate(tx.getTransactionManager());
    independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  void reserve(String ref,Duration call) {
    // Leave room for multipart calls, completion and registration before crash recovery.
    long grace=Math.max(900,call.toSeconds()*32);
    independent.executeWithoutResult(ignored->db.update("""
        insert into ouf_onboarding.staging_journal(staging_ref,next_at,deadline)
        values (?,clock_timestamp()+make_interval(secs=>?),clock_timestamp()+make_interval(secs=>?)+interval '24 hours')
        """,ref,grace,grace));
  }

  void discard(String ref) {
    // Successful completion of PUT is known here. No need for the crash grace period.
    db.update("""
        update ouf_onboarding.staging_journal set next_at=clock_timestamp(),deadline=clock_timestamp()+interval '24 hours'
        where staging_ref=? and state='WRITING' and next_at>clock_timestamp()
        """,ref);
  }

  private record Claim(String ref,UUID fence,int attempts) {}

  void recover(ManagedFileStagingStore store) { recover(store,Duration.ofMinutes(2)); }

  void recover(ManagedFileStagingStore store,Duration call) {
    for(int i=0;i<16;i++) {
      var pending=db.query("""
          with due as (
            select staging_ref from ouf_onboarding.staging_journal
            where state in ('WRITING','DELETING') and next_at<=clock_timestamp()
            order by next_at,staging_ref limit 1 for update skip locked
          )
          update ouf_onboarding.staging_journal j
             set state=case when attempts>=128 or deadline<=clock_timestamp()+make_interval(secs=>?) then 'PAUSED' else 'DELETING' end,
                 fence=gen_random_uuid(),next_at=clock_timestamp()+make_interval(secs=>?),
                 attempts=attempts+case when attempts>=128 or deadline<=clock_timestamp()+make_interval(secs=>?) then 0 else 1 end
            from due where j.staging_ref=due.staging_ref
          returning j.staging_ref,j.fence,j.attempts,j.state
          """,(r,n)->new Claim(r.getString(1),r.getObject(2,UUID.class),"PAUSED".equals(r.getString(4))?0:r.getInt(3)),
          call.toSeconds()+1,Math.max(300,call.toSeconds()+1),call.toSeconds()+1);
      if(pending.isEmpty()) return;
      var claim=pending.getFirst();
      if(claim.attempts()==0) continue;
      // A fresh snapshot AFTER the durable fence. Never infer absence from a failed SQL query.
      if(Boolean.TRUE.equals(db.queryForObject("""
          select exists(select from ouf_onboarding.managed_file_asset where staging_ref=?)
          """,Boolean.class,claim.ref()))) {
        finish(claim,"PAUSED",0);
        continue;
      }
      try {
        store.delete(claim.ref());
      } catch(RuntimeException failure) {
        boolean temporary=failure instanceof DomainFailure d && Boolean.TRUE.equals(d.properties().get("retryable"));
        long delay=DELAYS[Math.min(claim.attempts()-1,DELAYS.length-1)];
        long after=failure instanceof DomainFailure d && d.properties().get("retryAfter") instanceof Number n?n.longValue():0;
        finish(claim,temporary && claim.attempts()<128?"DELETING":"PAUSED",
            Math.max(after,delay+ThreadLocalRandom.current().nextLong(delay/5+1)));
        return;
      }
      // Keep a fence against late publishers even after a successful idempotent DELETE.
      finish(claim,"DELETED",0);
    }
  }

  private void finish(Claim claim,String state,long seconds) {
    db.update("""
        update ouf_onboarding.staging_journal set state=?,next_at=least(deadline,clock_timestamp()+make_interval(secs=>?)),
          fence=null where staging_ref=? and fence=? and state='DELETING'
        """,state,seconds,claim.ref(),claim.fence());
  }
}
