package it.comune.trieste.ouf.onboarding.application;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Moves the uploaded files through the states of V102. The notice, the start of the expiry and its end are three separate
 * commits. Whoever approves or starts to use a file locks it: the expiry either comes first, and refuses them, or sees them.
 */
@Service
final class UploadedFileExpiryWorker {
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(UploadedFileExpiryWorker.class);
  /** A protection has no event for its end. An approval has none at all. */
  private static final Duration PROTECTED=Duration.ofHours(1),DAY=Duration.ofDays(1);

  private record Work(UUID asset,UUID fence,String state,int failures,String ref) {}

  private final JdbcClient db;
  private final TransactionTemplate tx;
  private final UploadedFileExpiry expiry;
  private final ObjectProvider<ManagedFileStagingStore> storage;
  private final RowCsvReadings readings;
  private final ManagedOnboardingReviewService reviews;
  private final AtomicBoolean working=new AtomicBoolean();

  UploadedFileExpiryWorker(JdbcClient db,TransactionTemplate tx,UploadedFileExpiry expiry,
      ObjectProvider<ManagedFileStagingStore> storage,RowCsvReadings readings,
      ManagedOnboardingReviewService reviews) {
    this.db=db;
    this.tx=tx;
    this.expiry=expiry;
    this.storage=storage;
    this.readings=readings;
    this.reviews=reviews;
  }

  @Scheduled(fixedDelay=60000,initialDelayString="${ouf.onboarding.row-model.csv-resume-initial-ms:5000}")
  void poll() {
    // Without the storage of the uploads there is nothing to remove from.
    if (storage.getIfAvailable()==null || !working.compareAndSet(false,true)) return;
    Thread.startVirtualThread(()->{
      try {
        for (int n=0;n<2000 && step();n++);
      } catch (RuntimeException unavailable) {
        LOG.warn("UPLOADED_FILE_EXPIRY_DELAYED cause={}",unavailable.getClass().getSimpleName());
      } finally { working.set(false); }
    });
  }

  /** One step of one file. False when none is due, or when the storage or the database failed: the next would meet it too. */
  boolean step() {
    var claimed=claim();
    if (claimed.isEmpty()) return false;
    var w=claimed.get();
    try {
      if (!"EXPIRING".equals(w.state) && !Boolean.TRUE.equals(tx.execute(status->examine(w)))) return true;
      delete(w);
      return true;
    } catch (RuntimeException failure) {
      // Somebody is using this practice right now: it has precedence and the other files do not wait.
      boolean busy=busy(failure);
      String reason=busy?"PENDING":RowRetry.reason(failure);
      postpone(w,reason,RowRetry.seconds(w.failures,failure));
      LOG.warn("UPLOADED_FILE_EXPIRY_WAITING state={} reason={}",w.state,reason);
      return busy;
    }
  }

  // Spring translates a deadlock (40P01) but not the wait that lock_timeout ends (55P03).
  private static boolean busy(RuntimeException failure) {
    return failure instanceof PessimisticLockingFailureException
        || NestedExceptionUtils.getMostSpecificCause(failure) instanceof SQLException sql && "55P03".equals(sql.getSQLState());
  }

  /**
   * Every file is examined at least once a day. One left behind for longer than that means that ouf was stopped, that the
   * clock jumped or that an older database came back: its notice did not run with ouf in service, and starts again.
   */
  private Optional<Work> claim() {
    return db.sql("""
        with due as (
          select asset_id,state='NOTIFIED' and next_at<=clock_timestamp()-interval '1 day' as interrupted
          from ouf_onboarding.uploaded_file_expiry
          where state<>'EXPIRED' and next_at<=clock_timestamp() and (lease_until is null or lease_until<=clock_timestamp())
          order by next_at,asset_id limit 1 for update skip locked
        )
        update ouf_onboarding.uploaded_file_expiry e set fence=gen_random_uuid(),lease_until=clock_timestamp()+interval '90 seconds',
          state=case when due.interrupted then 'WAITING' else e.state end,notice_at=case when not due.interrupted then e.notice_at end
        from due join ouf_onboarding.managed_file_asset a using(asset_id) where e.asset_id=due.asset_id
        returning e.asset_id,e.fence,e.state,e.failures,a.staging_ref
        """).query((r,i)->new Work(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getString(3),r.getInt(4),r.getString(5))).optional();
  }

  /** True when the expiry has begun here. */
  private boolean examine(Work w) {
    // Less than the time after which PostgreSQL looks for a deadlock: it is always this side that gives way.
    db.sql("set local lock_timeout='500ms'").update();
    // The row is locked before the term is read: a term changed later examines the file again.
    if (db.sql("""
        select asset_id from ouf_onboarding.uploaded_file_expiry where asset_id=:a and fence=:f and lease_until>clock_timestamp() for update
        """).param("a",w.asset).param("f",w.fence).query(UUID.class).optional().isEmpty()) return false;
    var x=expiry.facts("select x.*,expires_at<=clock_timestamp() due from (%s) x where asset_id=:a".formatted(UploadedFileExpiry.FACTS))
        .param("a",w.asset).query().singleRow();
    if (protectedNow(w)) return false;
    if (!Boolean.TRUE.equals(x.get("near"))) return move(w,"WAITING",(Timestamp)x.get("notice_from"),null);
    if ("WAITING".equals(w.state) || !Boolean.TRUE.equals(x.get("due"))) return move(w,"NOTIFIED",(Timestamp)x.get("expires_at"),null);
    // The practices are locked before their file, in the order of an approval.
    var versions=versions(w,true);
    db.sql("select asset_id from ouf_onboarding.managed_file_asset where asset_id=:a for update").param("a",w.asset).query(UUID.class).single();
    // From here on nobody can cite, approve or profile the file, and what they committed before is visible.
    if (!versions.equals(versions(w,false))) return move(w,"NOTIFIED",null,Duration.ofSeconds(5)); // One was opened meanwhile.
    if (protectedNow(w)) return false;
    begin(w,versions,((Number)x.get("term")).intValue());
    return true;
  }

  private boolean protectedNow(Work w) {
    String protection=expiry.protection(w.asset);
    if (protection!=null) move(w,"WAITING",null,"APPROVED".equals(protection)?DAY:PROTECTED);
    return protection!=null;
  }

  private List<UUID> versions(Work w,boolean lock) {
    return db.sql("""
        select onboarding_version_id from ouf_onboarding.onboarding_version
        where onboarding_version_id in (select ouf_onboarding.uploaded_file_versions(:a)) order by onboarding_version_id
        """+(lock?" for update":"")).param("a",w.asset).query(UUID.class).list();
  }

  /** A new notice begins only from WAITING. The file is examined again within a day in any case. */
  private boolean move(Work w,String state,Timestamp until,Duration pause) {
    db.sql("""
        update ouf_onboarding.uploaded_file_expiry set state=:state,
          notice_at=case when :state='NOTIFIED' then coalesce(notice_at,clock_timestamp()) end,
          next_at=least(coalesce(cast(:until as timestamptz),clock_timestamp()+make_interval(secs=>:pause)),clock_timestamp()+interval '1 day'),
          failures=0,waiting_reason=null,fence=null,lease_until=null
        where asset_id=:a and fence=:f
        """).param("state",state).param("until",until,java.sql.Types.TIMESTAMP)
        .param("pause",pause==null?0:pause.toSeconds()).param("a",w.asset).param("f",w.fence).update();
    return false;
  }

  // The file is refused everywhere, its open practices are closed and its values leave the profiles, all in one commit.
  private void begin(Work w,List<UUID> versions,int term) {
    db.sql("""
        update ouf_onboarding.uploaded_file_expiry set state='EXPIRING',expired_at=clock_timestamp(),term_days=:term,
          reason='NEVER_APPROVED',failures=0,waiting_reason=null where asset_id=:a and fence=:f
        """).param("term",term).param("a",w.asset).param("f",w.fence).update();
    db.sql("update ouf_onboarding.managed_file_asset set status='EXPIRED' where asset_id=:a").param("a",w.asset).update();
    if (!versions.isEmpty()) {
      db.sql("""
          update ouf_onboarding.approval_challenge set status='INVALIDATED'
          where onboarding_version_id in (:versions) and status in ('CREATED','EXPIRED')
          """).param("versions",versions).update();
      // Closed like a withdrawn one: every automatic check of a CSV practice already leaves it alone.
      db.sql("""
          update ouf_onboarding.onboarding_version v set state='REVOKED',frozen_at=clock_timestamp(),updated_at=clock_timestamp(),
            configuration_hash='sha256:'||encode(sha256(convert_to(configuration::text,'UTF8')),'hex')
          where v.onboarding_version_id in (:versions) and v.state='DRAFT'
            and exists(select from ouf_onboarding.csv_practice p where p.practice_id=v.onboarding_version_id)
          """).param("versions",versions).update();
      reviews.closeExpired(versions);
    }
    db.sql("""
        delete from ouf_onboarding.codelist_profile_values
        where profile_id in (select profile_id from ouf_onboarding.file_profile where asset_id=:a)
        """).param("a",w.asset).update();
    db.sql("update ouf_onboarding.file_profile set redacted_sample='[]' where asset_id=:a and not codelist_protected")
        .param("a",w.asset).update(); // V102 empties every value of the row.
    readings.close(w.asset);
    versions.forEach(readings::close);
  }

  private void delete(Work w) {
    storage.getObject().delete(w.ref); // Removing it twice is the same as once.
    db.sql("""
        update ouf_onboarding.uploaded_file_expiry set state='EXPIRED',deleted_at=clock_timestamp(),failures=0,waiting_reason=null,
          fence=null,lease_until=null where asset_id=:a and fence=:f and state='EXPIRING'
        """).param("a",w.asset).param("f",w.fence).update();
  }

  private void postpone(Work w,String reason,long seconds) {
    db.sql("""
        update ouf_onboarding.uploaded_file_expiry set waiting_reason=:reason,failures=least(1000,failures+1),
          next_at=clock_timestamp()+make_interval(secs=>:wait),fence=null,lease_until=null
        where asset_id=:a and fence=:f and state<>'EXPIRED'
        """).param("reason",reason).param("wait",seconds).param("a",w.asset).param("f",w.fence).update();
  }
}
