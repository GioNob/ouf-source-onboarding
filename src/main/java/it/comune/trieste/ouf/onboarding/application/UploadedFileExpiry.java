package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * When an uploaded file that nobody approved expires, and the term that each tenant chooses (D-201). The states are in V102.
 * Every date is computed from the current term, so a new term applies at once to the files already uploaded.
 */
@Service
public class UploadedFileExpiry {
  /** Each tenant's administrators receive it through their roles, like any other permission. */
  public static final String MANAGE="ouf.managed-source.file.expiry.manage";
  private static final DateTimeFormatter DAY=DateTimeFormatter.ofPattern("d MMMM yyyy",Locale.ITALIAN).withZone(ZoneId.of("Europe/Rome"));

  // Of an expiry row e and its file a. The notice period starts when it is recorded, never before now.
  private static final String TERM="""
      coalesce((select t.days from ouf_onboarding.uploaded_file_term t where t.tenant_id=a.tenant_id order by t.version desc limit 1),:default)
      """;
  static final String FACTS="""
      select f.*,f.base-make_interval(days=>:notice) notice_from,
        greatest(f.base,coalesce(f.notice_at,greatest(clock_timestamp(),f.base-make_interval(days=>:notice)))+make_interval(days=>:notice)) expires_at,
        f.base-make_interval(days=>:notice)<=clock_timestamp() near
      from (select e.asset_id,e.state,e.notice_at,e.expired_at,e.counted_from,a.tenant_id,a.status,d.term,
          e.counted_from+make_interval(days=>d.term) base
        from ouf_onboarding.uploaded_file_expiry e join ouf_onboarding.managed_file_asset a using(asset_id)
          cross join lateral (select %s term) d) f
      """.formatted(TERM);

  private final JdbcClient db;
  private final TransactionTemplate tx;
  private final int defaultDays,noticeDays,minDays,maxDays;
  private final String retention;

  UploadedFileExpiry(JdbcClient db,TransactionTemplate tx,
      @Value("${ouf.onboarding.file-expiry.default-days:30}") int defaultDays,
      @Value("${ouf.onboarding.file-expiry.notice-days:7}") int noticeDays,
      @Value("${ouf.onboarding.file-expiry.min-days:7}") int minDays,
      @Value("${ouf.onboarding.file-expiry.max-days:365}") int maxDays,
      @Value("${ouf.onboarding.file-expiry.standard-retention-ref:retention://managed-files/30d}") String retention) {
    // V102 refuses to expire a file whose notice is shorter than seven days.
    if (noticeDays<7 || minDays<noticeDays || defaultDays<minDays || maxDays<defaultDays || maxDays>3650 || retention.isBlank())
      throw new IllegalArgumentException("ouf.onboarding.file-expiry");
    this.db=db;
    this.tx=tx;
    this.defaultDays=defaultDays;
    this.noticeDays=noticeDays;
    this.minDays=minDays;
    this.maxDays=maxDays;
    this.retention=retention;
  }

  JdbcClient.StatementSpec facts(String sql) { return db.sql(sql).param("default",defaultDays).param("notice",noticeDays); }

  String protection(UUID asset) {
    return db.sql("select ouf_onboarding.uploaded_file_protection(:a,:standard)").param("a",asset).param("standard",retention)
        .query(String.class).optional().orElse(null);
  }

  /** What to tell about each of these files. A protected one has no date: it is absent. */
  public Map<UUID,Map<String,Object>> of(Collection<UUID> assets) {
    var out=new HashMap<UUID,Map<String,Object>>();
    if (!assets.isEmpty()) facts("""
        select * from (%s) x where asset_id in (:assets)
          and (status='EXPIRED' or ouf_onboarding.uploaded_file_protection(asset_id,:standard) is null)
        """.formatted(FACTS)).param("standard",retention).param("assets",assets).query((r,i)->{
          boolean expired="EXPIRED".equals(r.getString("status"));
          Instant at=r.getTimestamp(expired?"expired_at":"expires_at").toInstant();
          String phase=expired?"EXPIRED":r.getBoolean("near")?"NOTICE":"SCHEDULED";
          return out.put(r.getObject("asset_id",UUID.class),Map.of("phase",phase,"at",at.toString(),"note",note(phase,at)));
        }).list();
    return out;
  }

  private static String note(String phase,Instant at) {
    String day=DAY.format(at);
    return switch (phase) {
      case "EXPIRED" -> "Il file è scaduto il giorno "+day+" perché nessuno lo ha approvato in tempo. Il contenuto non è più disponibile e "
          +"questa pratica non può continuare. Per riprendere chiedi alla chat un nuovo collegamento e carica di nuovo il file.";
      case "NOTICE" -> "Attenzione: il file scade il giorno "+day+". Se nessuno lo approva prima, ouf ne cancella il contenuto e dovrai caricarlo di nuovo.";
      default -> "Il file scade il giorno "+day+" se nessuno lo approva.";
    };
  }

  /** Every way in to a file asks here. */
  static void requireAvailable(JdbcClient db,UUID asset) { available(db,asset,""); }

  /** The caller starts to use the file in this transaction: from here on the expiry waits for it, and then sees it. */
  static void lockAvailable(JdbcClient db,UUID asset) { available(db,asset," for share"); }

  private static void available(JdbcClient db,UUID asset,String lock) {
    var status=db.sql("select status from ouf_onboarding.managed_file_asset where asset_id=:a"+lock).param("a",asset)
        .query(String.class).optional();
    if (!status.equals(Optional.of("EXPIRED"))) return;
    var at=db.sql("select expired_at from ouf_onboarding.uploaded_file_expiry where asset_id=:a").param("a",asset)
        .query((r,i)->r.getTimestamp(1).toInstant()).single();
    throw new DomainFailure(HttpStatus.GONE,"ONB_FILE_EXPIRED",note("EXPIRED",at),Map.of("expiredAt",at.toString()));
  }

  /** The file of a version, if it has one. */
  static Optional<UUID> file(JdbcClient db,UUID version) {
    return db.sql("""
        select a.asset_id from ouf_onboarding.onboarding_version v join ouf_onboarding.managed_file_asset a
          on a.asset_id::text=v.configuration#>>'{extractionProfile,selection,assetId}' where v.onboarding_version_id=:v
        """).param("v",version).query(UUID.class).optional();
  }

  /** The term of a tenant, its limits and who changed it. */
  public Map<String,Object> settings(String tenant) {
    var changes=db.sql("""
        select version,previous_days,days,changed_by,changed_at from ouf_onboarding.uploaded_file_term
        where tenant_id=:t order by version desc limit 21
        """).param("t",tenant).query((r,i)->Map.<String,Object>of("version",r.getInt(1),"from",r.getInt(2),"to",r.getInt(3),
            "by",r.getString(4),"at",r.getTimestamp(5).toInstant().toString())).list();
    var out=new LinkedHashMap<String,Object>();
    out.put("days",changes.isEmpty()?defaultDays:changes.getFirst().get("to"));
    out.put("version",changes.isEmpty()?0:changes.getFirst().get("version"));
    out.put("defaultDays",defaultDays);
    out.put("noticeDays",noticeDays);
    out.put("minDays",minDays);
    out.put("maxDays",maxDays);
    var window=PageWindow.of(changes,20);
    out.put("changes",window.items());
    if(window.more()) out.put("historyTruncated",true);
    return out;
  }

  /** How many files would enter their notice at once with this term, and how many already have it now. */
  public Map<String,Object> preview(String tenant,int days) {
    limits(days);
    return facts("""
        select count(*) files,count(*) filter (where near) now_near,
          count(*) filter (where counted_from+make_interval(days=>:days)-make_interval(days=>:notice)<=clock_timestamp()) then_near,
          clock_timestamp()+make_interval(days=>:notice) earliest
        from (%s) x where tenant_id=:t and state in ('WAITING','NOTIFIED')
          and ouf_onboarding.uploaded_file_protection(asset_id,:standard) is null
        """.formatted(FACTS)).param("days",days).param("t",tenant).param("standard",retention)
        .query((r,i)->Map.<String,Object>of("days",days,"files",r.getLong(1),"expiringNow",r.getLong(2),"expiringThen",r.getLong(3),
            "earliest",r.getTimestamp(4).toInstant().toString())).single();
  }

  private void limits(int days) {
    if (days<minDays || days>maxDays) throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"ONB_FILE_TERM_LIMITS",
        "Il termine deve essere fra "+minDays+" e "+maxDays+" giorni.");
  }

  /** One row of the register. The same command repeated is the same change. It deletes nothing: the files are examined again. */
  public Map<String,Object> change(String tenant,String subject,String issuer,String authentication,UUID command,int expected,int days) {
    limits(days);
    try {
      tx.executeWithoutResult(status->{
        var done=db.sql("select version,days from ouf_onboarding.uploaded_file_term where tenant_id=:t and command_key=:k")
            .param("t",tenant).param("k",command).query((r,i)->List.of(r.getInt(1),r.getInt(2))).optional();
        if (done.isPresent()) {
          if (!done.get().equals(List.of(expected+1,days))) throw stale();
          return;
        }
        var now=settings(tenant);
        if (!now.get("version").equals(expected)) throw stale();
        if (now.get("days").equals(days))
          throw new DomainFailure(HttpStatus.UNPROCESSABLE_ENTITY,"ONB_FILE_TERM_UNCHANGED","Il termine è già di "+days+" giorni.");
        db.sql("""
            insert into ouf_onboarding.uploaded_file_term
              (tenant_id,version,previous_days,days,changed_by,issuer,authentication_context_ref,command_key)
            values(:t,:v,:from,:to,:by,:issuer,:auth,:k)
            """).param("t",tenant).param("v",expected+1).param("from",now.get("days")).param("to",days).param("by",subject)
            .param("issuer",issuer).param("auth",authentication).param("k",command).update();
        db.sql("""
            update ouf_onboarding.uploaded_file_expiry e set next_at=least(next_at,clock_timestamp()) from ouf_onboarding.managed_file_asset a
            where a.asset_id=e.asset_id and a.tenant_id=:t and e.state in ('WAITING','NOTIFIED')
            """).param("t",tenant).update();
      });
    } catch (DuplicateKeyException concurrent) {
      throw stale();
    }
    return settings(tenant);
  }

  private static DomainFailure stale() {
    return new DomainFailure(HttpStatus.CONFLICT,"ONB_FILE_TERM_STALE","Il termine è stato cambiato nel frattempo. Rileggi e riprova.");
  }
}
