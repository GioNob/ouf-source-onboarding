package it.comune.trieste.ouf.onboarding.application;

import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ManagedFileChatHandoff {
  private static final String TABLE = "ouf_onboarding.managed_file_handoff";
  private static final Map<String,Object> LEGACY_PENDING = Map.of("status", "PENDING", "legacy", true);
  private final ManagedFileService files;
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final String publicOrigin;
  private final int waitSeconds;
  private final int retentionSeconds;

  @Autowired
  public ManagedFileChatHandoff(ManagedFileService files, JdbcTemplate db, TransactionTemplate tx,
      @Value("${ouf.authorization.ths.public-origin:}") String publicOrigin,
      @Value("${ouf.onboarding.wait-max-seconds}") int waitSeconds,
      @Value("${ouf.onboarding.handoff-retention-seconds}") int retentionSeconds) {
    this(files, db, tx, publicOrigin, waitSeconds, retentionSeconds, Clock.systemUTC());
  }

  ManagedFileChatHandoff(ManagedFileService files, JdbcTemplate db, TransactionTemplate tx,
      String publicOrigin, int waitSeconds, int retentionSeconds, Clock clock) {
    if (waitSeconds < 1 || waitSeconds > 3600 || retentionSeconds < 1)
      throw new IllegalArgumentException("waitMaxSeconds must be 1..3600 and handoffRetentionSeconds positive");
    this.files = files;
    this.db = db;
    this.tx = tx;
    this.publicOrigin = publicOrigin;
    this.waitSeconds = waitSeconds;
    this.retentionSeconds = retentionSeconds;
    this.clock = clock;
  }

  private record Receipt(UUID id, Instant issued, Instant until, String state, long version,
                         UUID asset, String code, boolean legacy, boolean retired) {
    static Receipt read(ResultSet rs, int row) throws SQLException {
      var until = rs.getTimestamp("wait_until");
      return new Receipt(rs.getObject("handoff_id", UUID.class), rs.getTimestamp("issued_at").toInstant(),
          until == null ? null : until.toInstant(), rs.getString("state"), rs.getLong("observation_version"),
          rs.getObject("asset_id", UUID.class), rs.getString("code"), rs.getBoolean("legacy"),
          rs.getBoolean("receipt_retired"));
    }
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }

  // A read must never restart the automatic wait. The immutable profile, not the browser, starts it.
  record HeaderWait(String reviewUrl,Instant until,Map<String,Object> next) {}

  HeaderWait headerWait(UUID asset,UUID profile) {
    var created=db.queryForObject("""
        select created_at from ouf_onboarding.file_profile where asset_id=? and profile_id=? and format='CSV'
        """,Timestamp.class,asset,profile);
    Instant until=created.toInstant().plusSeconds(waitSeconds);
    String url=ThsPublicOrigin.base(publicOrigin)+"/trusted-human/managed-files/?assetId="+asset+"&profileId="+profile;
    var human=Map.of("decisionKind","CHOOSE_FILE","reviewUrl",url);
    var message="Tocca a te. Controlla in OUF che la prima riga del CSV contenga solo nomi di colonne e conferma.";
    String reason="CSV_HEADER_CONFIRMATION_REQUIRED";
    if (!now().isBefore(until))
      return new HeaderWait(url,until,SourceApiNext.blocked("WAIT_DEADLINE_EXPIRED","HUMAN_THS",List.of(Map.of(
          "action","WAIT_FOR_HUMAN","reasonCode",reason,"human",human,"userMessage",message)),
          "L’attesa automatica è terminata. Puoi ancora controllare il file in OUF se è disponibile."));
    var next=SourceApiNext.step("WAIT_FOR_HUMAN",reason,message);
    next.put("actor","HUMAN_THS");
    next.put("human",human);
    next.put("deadline",until.toString());
    next.put("tool","ouf.wait");
    // Owner read selector only. MCP must bind it to a signed waitRef before calling ouf.wait.
    next.put("arguments",Map.of("assetId",asset,"profileId",profile));
    return new HeaderWait(url,until,next);
  }

  public Map<String,Object> issue(UUID commandKey, String tenant, String subject) {
    String base = ThsPublicOrigin.base(publicOrigin);
    reclaim();
    return tx.execute(ignored -> {
      insert(UUID.randomUUID(),commandKey,tenant,subject);
      var rows = db.query("select * from " + TABLE + " where command_key=? and tenant_id=? and subject_id=?",
          Receipt::read, commandKey, tenant, subject);
      if (rows.isEmpty()) throw conflict("ONB_HANDOFF_COMMAND_CONFLICT");
      var receipt = rows.getFirst();
      // This is the original command acknowledgement. Only /handoff observes later transitions.
      return issued(base,receipt.id(),receipt.issued(),receipt.until());
    });
  }

  static Map<String,Object> issued(String base,UUID id,Instant issued,Instant until) {
    return Map.of("handoffId",id,"pickerUrl",base+"/trusted-human/managed-files/?handoff="+id,
        "issuedAt",issued.toString(),"waitUntil",until.toString(),"state","PENDING","observationVersion","1");
  }

  private int insert(UUID id, UUID commandKey, String tenant, String subject) {
    Instant issued = now();
    return db.update("insert into " + TABLE + """
         (handoff_id, tenant_id, subject_id, command_key, issued_at, wait_until, state, observation_version, legacy)
         values (?, ?, ?, ?, ?, ?, 'PENDING', 1, false) on conflict (command_key) do nothing
        """, id, tenant, subject, commandKey, Timestamp.from(issued),
        Timestamp.from(issued.plusSeconds(waitSeconds)));
  }

  /** A direct upload has no chat link. Claim its receipt once, before contacting the Gateway. */
  public UUID reserveUpload(UUID commandKey, String tenant, String subject) {
    reclaim();
    UUID id = UUID.randomUUID();
    if (insert(id,commandKey,tenant,subject) != 1) throw conflict("ONB_HANDOFF_COMMAND_CONFLICT");
    db.update("update "+TABLE+" set direct_upload=true where handoff_id=?",id);
    return id;
  }

  public enum UploadState { NOT_STARTED, IN_PROGRESS, UNKNOWN, STAGED, REJECTED, EXPIRED }

  /** Only the picker sees an intermediate failure. Chat observes one final decision. */
  public String pickerState(UUID id,String tenant,String subject) {
    return picker(id,false,tenant,subject).get("uploadStatus");
  }

  public Map<String,String> picker(UUID id,boolean direct,String tenant,String subject) {
    var rows=db.query("select * from "+TABLE+" where "+(direct?"command_key":"handoff_id")+
        "=? and tenant_id=? and subject_id=? and direct_upload=?",
        (rs,i)->{
          var row=Receipt.read(rs,i);
          var state=row.retired()?UploadState.EXPIRED:"PENDING".equals(row.state())
              ? (!now().isBefore(row.until())?UploadState.EXPIRED:UploadState.valueOf(rs.getString("upload_phase")))
              : UploadState.valueOf(row.state());
          var out=new LinkedHashMap<String,String>();
          out.put("uploadStatus",state.name());
          out.put("uploadVersion",Long.toString(rs.getLong("upload_generation")));
          if(row.asset()!=null) {
            files.requireTenantOwner(row.asset(),tenant,subject);
            if(direct) out.put("assetId",row.asset().toString());
          }
          return out;
        },id,tenant,subject,direct);
    return rows.isEmpty() ? Map.of("uploadStatus",direct?"NOT_STARTED":"EXPIRED","uploadVersion","0"):rows.getFirst();
  }

  public Map<String,Object> uploadResult(UUID commandKey, String tenant, String subject) {
    var ids = db.queryForList("select handoff_id from " + TABLE +
        " where command_key=? and tenant_id=? and subject_id=?", UUID.class, commandKey, tenant, subject);
    return ids.isEmpty() ? Map.of("status","NOT_STARTED") : result(ids.getFirst(), tenant, subject);
  }

  /** Only the authenticated picker may bind a receipt to an exact choice of bytes and columns. */
  public record Upload(UUID id,String tenant,String subject,String intent,UUID attempt) {}

  public Upload upload(UUID id,String tenant,String subject,String digest,String media,String name,String choice,String edits) {
    return new Upload(id,tenant,subject,files.uploadIntent(digest,media,name,choice,edits),UUID.randomUUID());
  }

  /** The opaque receipt carried through the gateway identifies the attempt, never just the chat. */
  public Upload forwarded(UUID attempt,String tenant,String subject,String digest,String media,String name,String choice,String edits) {
    var ids=db.queryForList("select handoff_id from "+TABLE+" where upload_attempt=? and tenant_id=? and subject_id=?",
        UUID.class,attempt,tenant,subject);
    if(ids.isEmpty()) throw conflict("ONB_HANDOFF_UNAVAILABLE");
    return new Upload(ids.getFirst(),tenant,subject,files.uploadIntent(digest,media,name,choice,edits),attempt);
  }

  public Upload begin(UUID handoff,UUID key,long generation,String tenant,String subject,String digest,
                      String media,String name,String choice,String edits) {
    return tx.execute(ignored->{
      UUID id=handoff;
      if(id==null) {
        var existing=db.queryForList("select handoff_id from "+TABLE+
            " where command_key=? and tenant_id=? and subject_id=? and direct_upload and upload_phase='NOT_STARTED'",
            UUID.class,key,tenant,subject);
        id=existing.isEmpty()?reserveUpload(key,tenant,subject):existing.getFirst();
      }
      var upload=upload(id,tenant,subject,digest,media,name,choice,edits);
      prepare(upload,handoff==null?null:generation);
      return upload;
    });
  }

  void prepare(Upload upload) { prepare(upload,null); }

  private void prepare(Upload upload,Long generation) {
    if(db.update("update "+TABLE+"""
         set upload_intent=?,upload_attempt=?,upload_phase='IN_PROGRESS',upload_generation=upload_generation+1
         where handoff_id=? and tenant_id=? and subject_id=? and not receipt_retired
           and state='PENDING' and wait_until>? and upload_phase in ('NOT_STARTED','REJECTED')
           and (not direct_upload or (upload_phase='NOT_STARTED' and (upload_intent is null or upload_intent=?)))
           and (cast(? as bigint) is null or (not direct_upload and upload_generation=?))
        """,upload.intent(),upload.attempt(),upload.id(),upload.tenant(),upload.subject(),Timestamp.from(now()),
        upload.intent(),generation,generation)!=1) throw conflict("ONB_HANDOFF_OUTCOME_CONFLICT");
  }

  public void refuse(Upload upload) { transition(upload,UploadState.REJECTED); }

  public void transition(Upload upload,UploadState phase) {
    if(phase!=UploadState.UNKNOWN && phase!=UploadState.REJECTED && phase!=UploadState.NOT_STARTED)
      throw new IllegalArgumentException("Invalid upload transition");
    if(db.update("update "+TABLE+"""
         set upload_phase=?,upload_attempt=case when ? then upload_attempt end,
             upload_intent=case when ? then upload_intent end
         where handoff_id=? and tenant_id=? and subject_id=? and upload_attempt=?
           and state='PENDING' and wait_until>? and upload_phase in ('IN_PROGRESS','UNKNOWN')
        """,phase.name(),phase==UploadState.UNKNOWN,phase!=UploadState.REJECTED,
        upload.id(),upload.tenant(),upload.subject(),upload.attempt(),Timestamp.from(now()))!=1)
      throw conflict("ONB_HANDOFF_OUTCOME_CONFLICT");
  }

  /** Explicit human cancellation serializes with the commit. Fence even a POST still on its way here. */
  public void abandon(UUID key,boolean direct,long version,String tenant,String subject) {
    tx.executeWithoutResult(ignored->{
      if(direct && version==0) {
        var id=UUID.randomUUID();
        if(insert(id,key,tenant,subject)==1)
          db.update("update "+TABLE+" set direct_upload=true where handoff_id=?",id);
      }
      if(db.update("update "+TABLE+"""
           set upload_phase='REJECTED',upload_attempt=null,upload_intent=null,upload_generation=upload_generation+1
           where tenant_id=? and subject_id=? and direct_upload=? and upload_generation=? and state='PENDING'
             and wait_until>? and
          """+(direct?"command_key":"handoff_id")+"=?",tenant,subject,direct,version,Timestamp.from(now()),key)!=1)
        throw conflict("ONB_HANDOFF_OUTCOME_CONFLICT");
    });
  }

  /** A client-supplied receipt alone cannot confirm a header. Verify the THS binding against the actual bytes. */
  public Map<String,Object> registered(Upload upload) {
    return registered(upload,false);
  }

  private Map<String,Object> registered(Upload upload,boolean lock) {
    var rows=db.query("select * from "+TABLE+"""
         where handoff_id=? and tenant_id=? and subject_id=? and upload_intent=? and upload_attempt=? and not receipt_retired
        """+(lock?" for update":""),Receipt::read,upload.id(),upload.tenant(),upload.subject(),upload.intent(),upload.attempt());
    if(rows.isEmpty()) throw conflict("ONB_HANDOFF_UNAVAILABLE");
    var row=rows.getFirst();
    if("STAGED".equals(row.state())) {
      files.requireTenantOwner(row.asset(),upload.tenant(),upload.subject());
      return files.asset(row.asset());
    }
    if(!"PENDING".equals(row.state()) || !now().isBefore(row.until())) throw conflict("ONB_HANDOFF_OUTCOME_CONFLICT");
    return null;
  }

  /** Storage has already finished. Only database operations run under this receipt lock. */
  public Map<String,Object> register(Upload upload,String digest,List<String> header,
                                     java.util.function.Supplier<Map<String,Object>> create) {
    return tx.execute(ignored->{
      var previous=registered(upload,true);
      if(previous!=null) return previous;
      var asset=create.get();
      UUID id=(UUID)asset.get("asset_id");
      if(ManagedFileContentInspector.CSV.equals(asset.get("media_type")))
        files.confirmHeader(id,upload.tenant(),upload.subject(),digest,header);
      else files.requireTenantOwner(id,upload.tenant(),upload.subject());
      var at=Timestamp.from(now());
      if(db.update("update "+TABLE+"""
           set state='STAGED',asset_id=?,completed_at=?,observation_version=observation_version+1
           where handoff_id=? and state='PENDING' and observation_version=1 and wait_until>? and upload_attempt=?
          """,id,at,upload.id(),at,upload.attempt())!=1) throw conflict("ONB_HANDOFF_EXPIRED");
      return asset;
    });
  }

  public void complete(UUID id, UUID asset, String tenant, String subject) {
    files.requireTenantOwner(asset, tenant, subject);
    finish(id, tenant, subject, "STAGED", asset, null);
  }

  /** Reject a stale or foreign URL before streaming to the Gateway. Finish checks again after the upload. */
  public void checkUpload(UUID id, String tenant, String subject) {
    var states = db.queryForList("select case when tenant_id<>? or subject_id<>? or receipt_retired then 'UNAVAILABLE'"
        + " when state='PENDING' and wait_until<=? then 'EXPIRED' else state end from " + TABLE + " where handoff_id=?",
        String.class, tenant, subject, Timestamp.from(now()), id);
    if (states.isEmpty()) return; // Predecessor URL, bound only at completion.
    switch (states.getFirst()) {
      case "PENDING", "STAGED" -> { } // Finish reconciles the actual asset ID, including a replay.
      case "EXPIRED" -> throw conflict("ONB_HANDOFF_EXPIRED");
      case "UNAVAILABLE" -> throw conflict("ONB_HANDOFF_UNAVAILABLE");
      default -> throw conflict("ONB_HANDOFF_OUTCOME_CONFLICT");
    }
  }

  public void reject(UUID id, String tenant, String subject, String code) {
    if (!"FORMAT_UNSUPPORTED".equals(code) && !"SIZE_INVALID".equals(code))
      throw new IllegalArgumentException("unsupported file rejection code");
    finish(id, tenant, subject, "REJECTED", null, code);
  }

  private void finish(UUID id, String tenant, String subject, String state, UUID asset, String code) {
    reclaim();
    boolean expired = tx.execute(ignored -> {
      Timestamp firstSeen = Timestamp.from(now());
      // An unissued predecessor ID is first bound by the authenticated THS writer.
      if (db.update("insert into " + TABLE + """
           (handoff_id, tenant_id, subject_id, issued_at, state, observation_version, asset_id, code, completed_at, legacy)
           values (?, ?, ?, ?, ?, 1, ?, ?, ?, true) on conflict (handoff_id) do nothing
          """, id, tenant, subject, firstSeen, state, asset, code, firstSeen) == 1) return false;
      Receipt row = owned(id, tenant, subject, true);
      if (row == null || row.retired()) throw conflict("ONB_HANDOFF_UNAVAILABLE");
      Instant decision = now();
      if (expire(row, decision) || "EXPIRED".equals(row.state())) return true;
      if ("PENDING".equals(row.state())) {
        db.update("update " + TABLE + """
             set state=?, asset_id=?, code=?, completed_at=?, observation_version=observation_version+1
             where handoff_id=?
            """, state, asset, code, Timestamp.from(decision), id);
      } else if (!state.equals(row.state()) || !Objects.equals(asset, row.asset()) || !Objects.equals(code, row.code())) {
        throw conflict("ONB_HANDOFF_OUTCOME_CONFLICT");
      }
      return false;
    });
    // Commit the observed expiry even when this request must return a conflict.
    if (expired) throw conflict("ONB_HANDOFF_EXPIRED");
  }

  private Receipt owned(UUID id, String tenant, String subject, boolean lock) {
    var rows = db.query("select * from " + TABLE + " where handoff_id=? and tenant_id=? and subject_id=?" + (lock ? " for update" : ""),
        Receipt::read, id, tenant, subject);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private boolean expire(Receipt row, Instant decision) {
    if (!"PENDING".equals(row.state()) || decision.isBefore(row.until())) return false;
    db.update("update " + TABLE + """
         set state='EXPIRED', completed_at=wait_until, observation_version=observation_version+1 where handoff_id=?
        """, row.id());
    return true;
  }

  public Map<String,Object> result(UUID id, String tenant, String subject) {
    return tx.execute(ignored -> {
      Receipt row = owned(id, tenant, subject, false);
      if (row == null || row.retired()) return LEGACY_PENDING;
      boolean expired = false;
      if ("PENDING".equals(row.state()) && !now().isBefore(row.until())) {
        row = owned(id, tenant, subject, true);
        if (row == null || row.retired()) return LEGACY_PENDING;
        expired = expire(row, now());
      }
      String state = expired ? "EXPIRED" : row.state();
      var result = new LinkedHashMap<String,Object>();
      result.put("status", state);
      if (row.legacy()) {
        result.put("legacy", true);
      } else {
        result.put("state", state);
        result.put("observationVersion", Long.toString(row.version() + (expired ? 1 : 0)));
        result.put("issuedAt", row.issued().toString());
        result.put("waitUntil", row.until().toString());
      }
      if (row.asset() != null) {
        files.requireTenantOwner(row.asset(), tenant, subject);
        result.put("assetId", row.asset());
        // Additive (contract ouf.extraction-unit.v1 §3.2) on the durable branch only: the legacy observation stays byte-identical.
        if (!row.legacy() && files.asset(row.asset()).get("media_type") instanceof String mediaType) result.put("mediaType", mediaType);
      }
      if (row.code() != null) result.put("code", row.code());
      return result;
    });
  }

  // Indexed, bounded maintenance on picker writes. No timer or locks across HTTP requests.
  private void reclaim() {
    Instant instant = now();
    db.update("update " + TABLE + """
         set state='EXPIRED', completed_at=wait_until, observation_version=observation_version+1
         where handoff_id in (select handoff_id from ouf_onboarding.managed_file_handoff
           where state='PENDING' and wait_until<=? order by wait_until limit 64 for update skip locked)
        """, Timestamp.from(instant));
    Timestamp cutoff = Timestamp.from(instant.minusSeconds(retentionSeconds));
    db.update("delete from " + TABLE + """
         where handoff_id in (select handoff_id from ouf_onboarding.managed_file_handoff
           where legacy and not receipt_retired and completed_at<=? order by completed_at limit 64 for update skip locked)
        """, cutoff);
    // Keep the issued ID and command binding: an old URL must never become an unissued legacy ID.
    db.update("update " + TABLE + """
         set receipt_retired=true, asset_id=null, code=null, upload_intent=null, upload_attempt=null
         where handoff_id in (select handoff_id from ouf_onboarding.managed_file_handoff
           where not legacy and not receipt_retired and completed_at<=?
           order by completed_at limit 64 for update skip locked)
        """, cutoff);
  }

  private static DomainFailure conflict(String code) {
    return new DomainFailure(HttpStatus.CONFLICT, code, code);
  }
}
