package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.QuarantineReminders.*;
import static it.comune.trieste.ouf.onboarding.application.QuarantineChannel.*;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Like UploadedFileExpiryWorker, claim one item with a fence and release the connection before I/O. */
@Service
@ConditionalOnProperty(name={"ouf.onboarding.row-model.enabled","ouf.onboarding.row-model.v2-enabled"},havingValue="true")
final class QuarantineReminderWorker {
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(QuarantineReminderWorker.class);
  private final AtomicBoolean preparing=new AtomicBoolean();
  private final AtomicBoolean working=new AtomicBoolean();
  private final JdbcClient db;
  private final QuarantineReminders notices;
  private final Optional<QuarantineChannel> configured;
  private final CanonicalHash hashes;
  private final String origin;

  QuarantineReminderWorker(JdbcClient db,QuarantineReminders notices,Optional<QuarantineChannel> configured,
      CanonicalHash hashes,@Value("${ouf.authorization.ths.public-origin:}") String origin) {
    this.db=db;
    this.notices=notices;
    this.configured=configured;
    this.hashes=hashes;
    this.origin=origin;
  }

  @Scheduled(fixedDelay=3600000,initialDelayString="${ouf.onboarding.row-model.csv-resume-initial-ms:5000}")
  void prepare() {
    if(!preparing.compareAndSet(false,true)) return;
    Thread.startVirtualThread(()->{
      try { discover(); } finally { preparing.set(false); }
    });
  }

  private void discover() {
    try {
      for (int i=0;i<16 && notices.enqueue()==512;i++);
    } catch (RuntimeException unavailable) {
      LOG.warn("QUARANTINE_REMINDERS_DELAYED cause={}",unavailable.getClass().getSimpleName());
    }
  }

  @Scheduled(fixedDelay=5000,initialDelayString="${ouf.onboarding.row-model.csv-resume-initial-ms:5000}")
  void poll() {
    if (configured.isEmpty() || !working.compareAndSet(false,true)) return;
    Thread.startVirtualThread(()->{
      try {
        for (int i=0;i<16 && step(configured.get());i++);
      } catch (RuntimeException failure) {
        LOG.warn("QUARANTINE_DELIVERY_DELAYED cause={}",failure.getClass().getSimpleName());
      } finally { working.set(false); }
    });
  }

  record Work(UUID id,UUID fence,Recipient recipient,String month,boolean current,String digest,
              int attempts,Instant deadline,boolean exhausted,boolean probe,String dependency) {}

  boolean step(QuarantineChannel channel) {
    var claim=db.sql("""
        with due as (
          select notice_id,state='EXHAUSTED' probe,
            state='PENDING' and (attempts>=128 or started_at<=clock_timestamp()-interval '24 hours') exhausted
          from ouf_onboarding.quarantine_reminder where state in ('PENDING','EXHAUSTED')
            and next_at<=clock_timestamp() and (lease_until is null or lease_until<=clock_timestamp())
          order by next_at,notice_id limit 1 for update skip locked
        )
        update ouf_onboarding.quarantine_reminder r set fence=gen_random_uuid(),
          lease_until=clock_timestamp()+interval '90 seconds',
          started_at=coalesce(started_at,clock_timestamp()),
          attempts=attempts+case when probe or exhausted then 0 else 1 end,
          cumulative_attempts=cumulative_attempts+case when probe or exhausted then 0 else 1 end
        from due where r.notice_id=due.notice_id
        returning r.*,probe,exhausted,period=%s this_month,
          least(lease_until,started_at+interval '24 hours',
            ((period+interval '1 month') at time zone 'Europe/Rome')) deadline
        """.formatted(PERIOD)).query((r,i)->new Work(r.getObject("notice_id",UUID.class),r.getObject("fence",UUID.class),
            new Recipient(r.getString("tenant_id"),r.getString("issuer"),r.getString("subject_id")),
            YearMonth.from(r.getObject("period",LocalDate.class)).toString(),r.getBoolean("this_month"),r.getString("payload_hash"),
            r.getInt("attempts"),r.getTimestamp("deadline").toInstant(),r.getBoolean("exhausted"),
            r.getBoolean("probe"),r.getString("dependency"))).optional();
    if (claim.isEmpty()) return false;
    var w=claim.get();
    try {
      if (w.probe()) {
        if (w.dependency()!=null && !Dependency.SUMMARY.name().equals(w.dependency()) && channel.healthy(Dependency.valueOf(w.dependency()))) renew(w);
        else finish(w,"EXHAUSTED",3600,w.dependency());
      } else {
        finish(w,send(w,channel),0,w.dependency());
      }
    } catch (Unavailable wait) {
      boolean exhausted=w.probe() || w.attempts()>=128;
      finish(w,exhausted?"EXHAUSTED":"PENDING",Math.max(wait.retryAfter,exhausted?3600:RowRetry.seconds(w.attempts()-1)),
          w.probe()?w.dependency():wait.dependency.name());
      return false;
    } catch (SecurityException denied) {
      finish(w,"WITHHELD",0,null);
    } catch (RuntimeException failure) {
      if (DatabaseFailure.classify(failure)!=DatabaseFailure.NONE) throw failure;
      finish(w,"BLOCKED",0,null);
    }
    return true;
  }

  String send(Work w,QuarantineChannel channel) {
    if (w.exhausted()) return "EXHAUSTED";
    // Even an expired or revoked envelope can have a lost receipt. Never send on uncertainty.
    if (w.digest()!=null && channel.delivered(w.id(),w.digest())) return "DELIVERED";
    if (!w.current()) return "WITHHELD";
    if (!Instant.now().isBefore(w.deadline())) return "EXHAUSTED";
    var actor=channel.current(w.recipient()).orElseThrow(SecurityException::new);
    if (!Recipient.of(actor).equals(w.recipient())) throw new SecurityException();
    var groups=notices.current(actor);
    if (groups.isEmpty()) return "WITHHELD";
    var message=new Message(w.month(),ThsPublicOrigin.base(origin)+PAGE,groups);
    String hash=hashes.of(message);
    if (w.digest()!=null && !w.digest().equals(hash)) return "WITHHELD";
    if (db.sql("""
        update ouf_onboarding.quarantine_reminder set payload_hash=?,dependency='CHANNEL'
        where notice_id=? and fence=? and lease_until>clock_timestamp() and state='PENDING'
          and started_at>clock_timestamp()-interval '24 hours' and period=%s
        """.formatted(PERIOD)).param(hash).param(w.id()).param(w.fence()).update()!=1) return "EXHAUSTED";
    channel.deliver(w.id(),hash,w.recipient(),message,w.deadline());
    return "DELIVERED";
  }

  private void finish(Work w,String state,long seconds,String dependency) {
    db.sql("""
        update ouf_onboarding.quarantine_reminder set state=:state,fence=null,lease_until=null,
          delivered_at=case when :state='DELIVERED' then clock_timestamp() end,
          next_at=clock_timestamp()+make_interval(secs=>:seconds),dependency=:dependency
        where notice_id=:id and fence=:f and lease_until>clock_timestamp()
        """).param("state",state).param("id",w.id()).param("f",w.fence()).param("dependency",dependency,java.sql.Types.VARCHAR)
        .param("seconds","EXHAUSTED".equals(state)?Math.max(3600,seconds):seconds).update();
  }

  private void renew(Work w) {
    db.sql("""
        update ouf_onboarding.quarantine_reminder set state='PENDING',fence=null,lease_until=null,
          session_no=session_no+1,started_at=null,attempts=0,next_at=clock_timestamp()
        where notice_id=? and fence=? and lease_until>clock_timestamp() and state='EXHAUSTED'
        """).param(w.id()).param(w.fence()).update();
  }
}
