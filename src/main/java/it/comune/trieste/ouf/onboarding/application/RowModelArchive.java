package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.SourceApiService.failure;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@ConditionalOnProperty(name="ouf.onboarding.row-model.enabled", havingValue="true")
public class RowModelArchive {
  public record Scope(UUID practiceRef, UUID analysisId) {}
  public record Event(int version, UUID id, Instant recordedAt, String requestHash, ObjectNode material, String actor, String authContext) {
    public String state() { return material.get("state").asText(); }
    public String sourceId() { return material.at("/source/sourceId").asText(); }
    public UUID profileId() { return UUID.fromString(material.at("/source/unitProfileRef/profileId").asText()); }
    public String configurationHash() {
      // APPROVAL-01..04. Version/expiry are independent concurrency guards.
      var card = JSON.createObjectNode();
      for (String field : List.of("batchId","source","extraction","policy","profileHash","ruleHash","catalog","generation","contract","contracts",
          "model","candidate","proposal","state","revision"))
        if (material.has(field)) card.set(field,material.get(field));
      return hash(card);
    }
  }

  private final JdbcClient db;

  void saveCodes(JsonNode basis,JsonNode receipts,int version) {
    CodelistReview.save(db,basis,receipts,version);
  }

  JsonNode summaries(UUID practice,JsonNode model) {
    return CodelistReview.summaries(db,practice,model);
  }

  void approveCodes(UUID practice,JsonNode model,UUID decision,int version) {
    CodelistReview.summaries(db,practice,model);
    CodelistReview.approve(db,practice,model,decision,version);
  }
  @org.springframework.beans.factory.annotation.Value("${ouf.authorization.analysis-mandate.installation:}")
  private String installation;
  @org.springframework.beans.factory.annotation.Value("${ouf.authorization.analysis-mandate.mcp-workload:}")
  private String workload;
  @org.springframework.beans.factory.annotation.Value("${ouf.authorization.analysis-mandate.issuer:}")
  private String issuer;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private org.springframework.beans.factory.ObjectProvider<it.comune.trieste.ouf.onboarding.authorization.AnalysisMandateRegistry> mandates;

  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry policies;

  // The signed batch is M8's analysis_id, not the UUID of the model. In append
  // the share lock serializes the final check with revoke/expire. No network here.
  void mandate(PrincipalContext actor, String batch, SourceUnitProfiles.Reference pin) {
    if (!pin.equals(mandate(actor,batch))) throw new SecurityException();
  }

  SourceUnitProfiles.Reference mandate(PrincipalContext actor,String batch) {
    if (actor.actorType()!=PrincipalContext.ActorType.HUMAN || !workload.equals(actor.servicePrincipalId())
        || !actor.issuer().equals(issuer)) throw new SecurityException();
    return mandate(actor.tenantId(),actor.subjectId(),batch);
  }

  // Semantic and THS have their own identities. Check the original delegation
  // independently of the caller's authority, including on a late callback.
  void requireDelegation(String tenant,Scope scope) {
    record Owner(String subject,String batch) {}
    var owner=db.sql("""
        select c.subject_id,b.batch_id from ouf_onboarding.row_model_batch b
        join ouf_onboarding.api_conversation c using(tenant_id,practice_id)
        where b.tenant_id=:t and b.analysis_id=:a and b.practice_id=:p
        """).param("t",tenant).param("p",scope.practiceRef()).param("a",scope.analysisId())
        .query((r,i)->new Owner(r.getString(1),r.getString(2))).optional().orElseThrow(SecurityException::new);
    var pin=mandate(tenant,owner.subject(),owner.batch());
    if (!scope.practiceRef().equals(resolve(tenant,owner.subject(),pin.profileId()))) throw stale();
  }

  private static final String LATEST="""
      from ouf_authorization.analysis_mandate_file_unit m
      where m.installation=:i and m.analysis_id=:batch and m.tenant=:t and m.subject_id=:u
        and not exists(select from ouf_authorization.analysis_mandate_file_unit n
          where (n.installation,n.analysis_id)=(m.installation,m.analysis_id) and n.generation>m.generation)
      """;

  record SelectionMandate(UUID ref,Instant expiry) {}

  Optional<SelectionMandate> selectionMandate(PrincipalContext actor,String plan) {
    if(!issuer.equals(actor.issuer()) || workload.isBlank() || installation.isBlank()
        || actor.servicePrincipalId()!=null && !workload.equals(actor.servicePrincipalId())) throw new SecurityException();
    db.sql("select bundle_id from ouf_authorization.active_policy_bundle where singleton_key for share")
        .query(String.class).optional().orElseThrow(SecurityException::new);
    return db.sql("select m.mandate_ref,m.expires_at_ms,m.policy_bundle_hash,m.issued_at_ms,array_to_string(m.operations,' ') "+LATEST+"""
        and m.issuer=:issuer and m.mcp_workload=:w and m.table_discovery_version=1 and m.unit_ref='table:0'
        and m.state='ACTIVE' and m.version=1 and m.issued_at_ms<=extract(epoch from clock_timestamp())*1000
        and m.expires_at_ms>extract(epoch from clock_timestamp())*1000 for share of m
        """).param("i",installation).param("batch",plan).param("t",actor.tenantId()).param("u",actor.subjectId())
        .param("issuer",issuer).param("w",workload).query((r,i)->{
          if(!policies.keepsMandate(r.getString(3),Instant.ofEpochMilli(r.getLong(4)),actor.tenantId(),actor.subjectId(),
              List.of(r.getString(5).split(" ")))) throw new SecurityException();
          return new SelectionMandate(r.getObject(1,UUID.class),Instant.ofEpochMilli(r.getLong(2)));
        }).optional();
  }

  /**
   * Resolve the signed table plan on each transition, including SERVICE callbacks. A revoked or cancelled delegation
   * cannot commit. A new command needs it in force. What was commanded while it was in force continues after its
   * natural end, so an outage of days does not waste it.
   */
  void tableMandate(String tenant,String subject,String ownerIssuer,String batch,UUID asset,SourceUnitProfiles.Reference pin,
                    boolean continuing) {
    if (mandates==null || mandates.getIfAvailable()==null || policies==null || installation.isBlank() || workload.isBlank()
        || issuer.isBlank() || !issuer.equals(ownerIssuer) || !batch.matches("[a-f0-9]{64}")) throw new SecurityException();
    // Serialize with an activation. The mandate is locked after the policy, as everywhere else.
    db.sql("select bundle_id from ouf_authorization.active_policy_bundle where singleton_key for share")
        .query(String.class).optional().orElseThrow(SecurityException::new);
    record Mandate(String policy,java.time.Instant issued,List<String> operations) {}
    var mandate=db.sql("select m.policy_bundle_hash,m.issued_at_ms,array_to_string(m.operations,' ') "+LATEST+"""
          and m.issuer=:issuer
          and m.table_discovery_version=1 and m.unit_ref='table:0' and m.asset_id=:asset and m.profile_id=:profile
          and m.profile_version=:pv and m.schema_hash=:h and m.mcp_workload=:w
          and extract(epoch from clock_timestamp())*1000 >= m.issued_at_ms
          and (m.state='ACTIVE' and m.version=1
              and (:continuing or extract(epoch from clock_timestamp())*1000 < m.expires_at_ms)
            or :continuing and m.state='EXPIRED' and m.terminal_reason in ('ABSOLUTE_DEADLINE','FIRST_ROUND_COMPLETE'))
        for share of m
        """).param("i",installation).param("batch",batch).param("t",tenant).param("u",subject).param("continuing",continuing)
        .param("issuer",issuer).param("w",workload).param("asset",asset).param("profile",pin.profileId())
        .param("pv",pin.profileVersion()).param("h",pin.schemaHash().substring(7))
        .query((r,n)->new Mandate(r.getString(1),java.time.Instant.ofEpochMilli(r.getLong(2)),List.of(r.getString(3).split(" "))))
        .optional().orElseThrow(SecurityException::new);
    if (!policies.keepsMandate(mandate.policy(),mandate.issued(),tenant,subject,mandate.operations())) throw new SecurityException();
  }

  /** A recorded decision of a person. Anything else that stops a verification may pass. */
  boolean withdrawn(String tenant,String subject,String batch) {
    return db.sql("select m.state='REVOKED' or coalesce(m.terminal_reason in ('CLOSED','CANCELLED'),false) "+LATEST)
        .param("i",installation).param("batch",batch).param("t",tenant).param("u",subject)
        .query(Boolean.class).optional().orElse(false);
  }

  private boolean apiRegistryAvailable() {
    return mandates!=null && mandates.getIfAvailable()!=null && !installation.isBlank() && !workload.isBlank() && !issuer.isBlank();
  }

  enum MandateState { ACTIVE, REVOKED, EXPIRED }

  // This is a lookup of the original authority, never a grant. Older reservations have only
  // the batch, unit and exact deadline. Do not select the newest row or guess on ambiguity.
  MandateState originalMandate(String tenant,String subject,String batch,SourceUnitProfiles.Reference unit,
                               UUID ref,long generation,Instant expires) {
    if (!apiRegistryAvailable()) throw failure(HttpStatus.SERVICE_UNAVAILABLE,"CODELIST_MANDATE_UNAVAILABLE",false);
    if (!batch.matches("[a-f0-9]{64}")) throw new SecurityException();
    var matches=db.sql("""
        select m.state,extract(epoch from clock_timestamp())*1000 >= m.expires_at_ms
        from ouf_authorization.analysis_mandate_api m
        where m.installation=:i and m.analysis_id=:batch and m.tenant=:t and m.subject_id=:u
          and m.issuer=:issuer and m.mcp_workload=:w and m.discovery_kind='API_SCHEMA' and m.discovery_version=1
          and m.unit_ref='collection:0' and m.profile_id=:id and m.profile_version=:v and m.schema_hash=:h
          and m.expires_at_ms=:expires
          and (:legacy or (m.mandate_ref=:ref and m.generation=:generation))
        limit 2 for share of m
        """).param("i",installation).param("batch",batch).param("t",tenant).param("u",subject)
        .param("issuer",issuer).param("w",workload).param("id",unit.profileId()).param("v",unit.profileVersion())
        .param("h",unit.schemaHash().substring(7)).param("expires",expires.toEpochMilli())
        .param("legacy",ref==null && generation==0).param("ref",ref,java.sql.Types.OTHER).param("generation",generation)
        .query((r,i)->{
          var state=MandateState.valueOf(r.getString(1));
          return state==MandateState.ACTIVE && r.getBoolean(2) ? MandateState.EXPIRED : state;
        }).list();
    if (matches.size()!=1) throw failure(HttpStatus.SERVICE_UNAVAILABLE,"CODELIST_MANDATE_UNAVAILABLE",false);
    return matches.getFirst();
  }

  SourceUnitProfiles.Reference mandate(String tenant,String subject,String batch) {
    if (!apiRegistryAvailable() || !batch.matches("[a-f0-9]{64}")) throw new SecurityException();
    return db.sql("""
        select m.profile_id,m.profile_version,m.unit_ref,u.schema_hash from ouf_authorization.analysis_mandate_api m
        join ouf_onboarding.api_unit_snapshot u on u.profile_id=m.profile_id and u.profile_version=m.profile_version
          and u.tenant_id=m.tenant and u.prepared_by=m.subject_id and u.schema_hash='sha256:'||m.schema_hash
          and u.status='READY'
        join ouf_authorization.active_policy_bundle a on a.singleton_key
        join ouf_authorization.policy_bundle b on (a.bundle_id,a.version)=(b.bundle_id,b.version)
          and b.content_hash='sha256:'||m.policy_bundle_hash
        where m.installation=:i and m.analysis_id=:batch and m.tenant=:t and m.subject_id=:u and m.issuer=:issuer
          and m.discovery_kind='API_SCHEMA' and m.discovery_version=1 and m.unit_ref='collection:0'
          and m.mcp_workload=:workload
          and m.state='ACTIVE' and m.version=1
          and extract(epoch from clock_timestamp())*1000 >= m.issued_at_ms
          and extract(epoch from clock_timestamp())*1000 < m.expires_at_ms
        for share of m,a
        """).param("i",installation).param("batch",batch).param("t",tenant).param("u",subject)
        .param("issuer",issuer).param("workload",workload)
        .query((r,i)->new SourceUnitProfiles.Reference(r.getObject(1,UUID.class),r.getInt(2),r.getString(3),r.getString(4)))
        .optional().orElseThrow(SecurityException::new);
  }

  CodelistFirstLot.Authority preliminary(String tenant,String batch,UUID practice,JsonNode profile,RowSemantic.Release release) {
    CodelistPractice.requireProfile(profile);
    return db.sql("""
        select u.collection,u.fields_sha256,m.expires_at_ms,m.mandate_ref,m.generation
        from ouf_authorization.analysis_mandate_api m
        join ouf_onboarding.api_unit_snapshot u on u.profile_id=m.profile_id and u.tenant_id=m.tenant
        join ouf_onboarding.api_conversation c on c.practice_id=:p and c.subject_id=m.subject_id and c.tenant_id=m.tenant
        where m.installation=:i and m.analysis_id=:batch and m.tenant=:t and m.state='ACTIVE'
          and m.profile_id=:id and m.version=1 and m.expires_at_ms>extract(epoch from clock_timestamp())*1000
        """).param("p",practice).param("i",installation).param("batch",batch).param("t",tenant)
        .param("id",UUID.fromString(profile.at("/unitProfileRef/profileId").asText()))
        .query((r,i)->new CodelistFirstLot.Authority(batch,profile,release.catalog(),release.generation(),
            r.getString(1),r.getString(2),Instant.ofEpochMilli(r.getLong(3)),r.getObject(4,UUID.class),r.getLong(5))).optional().orElseThrow(SecurityException::new);
  }

  void beforeRead(PrincipalContext actor,Scope scope) {
    String batch=db.sql("""
        select batch_id from ouf_onboarding.row_model_batch where tenant_id=:tenant and analysis_id=:id and practice_id=:p
        """).param("tenant",actor.tenantId()).param("id",scope.analysisId()).param("p",scope.practiceRef())
        .query(String.class).optional().orElseThrow(SecurityException::new);
    mandate(actor,batch);
  }

  RowModelArchive(JdbcClient db) {
    this.db = db;
  }

  public UUID resolve(PrincipalContext actor, UUID profile) {
    return resolve(actor.tenantId(),actor.subjectId(),profile);
  }

  UUID resolve(String tenant,String subject,UUID profile) {
    var matches = db.sql("""
        select p.practice_id from ouf_onboarding.api_conversation p
        join ouf_onboarding.api_conversation_selection s using (practice_id)
        join ouf_onboarding.api_unit_snapshot u on u.profile_id=s.profile_id and u.source_id=s.source_id
          and u.tenant_id=p.tenant_id and u.prepared_by=p.subject_id and u.binding_ref=p.binding_ref
          and u.collection=s.collection and u.status='READY'
        where p.tenant_id=:t and p.subject_id=:u and s.profile_id=:id and s.completed_at is null
          and p.credential_state='BINDING_AVAILABLE'
          and not exists (select 1 from ouf_onboarding.api_conversation_selection earlier
            where earlier.practice_id=p.practice_id and earlier.completed_at is null and earlier.ordinal<s.ordinal)
        limit 2
        """).param("t",tenant).param("u",subject).param("id",profile).query(UUID.class).list();
    if (matches.size()!=1) throw stale();
    return matches.getFirst();
  }

  public void requireCurrent(Scope scope, Event event) {
    var ref=event.material().at("/source/unitProfileRef");
    boolean match=db.sql("""
        select exists(select 1 from ouf_onboarding.api_conversation c
          join ouf_onboarding.api_conversation_selection s using(practice_id)
          join ouf_onboarding.api_unit_snapshot u on u.profile_id=s.profile_id
          where c.practice_id=:p and c.credential_state='BINDING_AVAILABLE'
          and s.completed_at is null and c.tenant_id=u.tenant_id and c.subject_id=u.prepared_by
          and c.binding_ref=u.binding_ref and s.collection=u.collection and s.source_id=u.source_id
          and u.status='READY' and u.profile_id=:id and u.profile_version=:v and u.schema_hash=:hash and u.source_id=:source
          and u.extraction=cast(:extraction as jsonb)
            and (cast(:epoch as text) is null or (u.epoch=:epoch and not exists(
              select 1 from ouf_onboarding.api_conversation_schema_notice n
              where n.tenant_id=u.tenant_id and n.source_id=u.source_id and n.collection=u.collection
                and n.state='OPEN' and (n.observed_schema_version<>u.schema_version
                  or n.observed_fingerprint<>u.fields_sha256)))))
        """).param("p",scope.practiceRef()).param("id",event.profileId()).param("v",ref.path("profileVersion").intValue())
        .param("hash",ref.path("schemaHash").asText()).param("source",event.sourceId())
        .param("extraction",canonical(event.material().required("extraction")))
        .param("epoch",event.material().path("lotEpoch").textValue(),java.sql.Types.VARCHAR)
        .query(Boolean.class).single();
    if (!match) throw stale();
  }

  public Optional<Event> current(String tenant, Scope scope) { return find(tenant,scope,null); }

  // Called inside append, under the same practice fence as the event.
  void eligible(PrincipalContext actor,Scope scope,Instant since) {
    if (!db.sql("""
        select exists(select 1 from ouf_onboarding.api_conversation
          where practice_id=:p and tenant_id=:t and subject_id=:u and created_at>=:since)
        """).param("p",scope.practiceRef()).param("t",actor.tenantId()).param("u",actor.subjectId())
        .param("since",java.sql.Timestamp.from(since)).query(Boolean.class).single()) throw stale();
  }

  void bind(String tenant, Scope scope, String batch, Instant eligibleFrom) {
    if (db.sql("""
        insert into ouf_onboarding.row_model_batch(tenant_id,batch_id,analysis_id,practice_id)
        select :t,:b,:a,:p from ouf_onboarding.api_conversation where practice_id=:p and created_at>=:since
        on conflict do nothing
        """).param("t",tenant).param("b",batch).param("since",java.sql.Timestamp.from(eligibleFrom)).param("a",scope.analysisId()).param("p",scope.practiceRef())
        .update()!=1) throw stale();
  }

  boolean replay(String tenant, UUID command, String hash) {
    var prior = db.sql("select request_hash from ouf_onboarding.row_model_command where tenant_id=:t and command_key=:k")
        .param("t",tenant).param("k",command).query(String.class).optional();
    if (prior.isPresent() && !hash.equals(prior.get()))
      throw failure(HttpStatus.CONFLICT,"ROW_COMMAND_CONFLICT",false);
    return prior.isPresent();
  }

  void command(String tenant, Scope scope, UUID command, String hash) {
    if (db.sql("""
        insert into ouf_onboarding.row_model_command(tenant_id,command_key,request_hash,analysis_id)
        values (:t,:k,:h,:a) on conflict do nothing
        """).param("t",tenant).param("k",command).param("h",hash).param("a",scope.analysisId()).update()!=1)
      throw stale();
  }

  public List<Scope> batches(String tenant, UUID after) {
    return db.sql("""
        select practice_id,analysis_id from ouf_onboarding.row_model_batch where tenant_id=:t
        and (cast(:after as uuid) is null or analysis_id>:after) order by analysis_id limit 100
        """).param("t",tenant).param("after",after,java.sql.Types.OTHER)
        .query((rs,i) -> new Scope(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class))).list();
  }

  // Reserve the identity before effects. Incomplete notifications can resume after a crash.
  public boolean notified(String tenant, String id, String hash) {
    db.sql("""
        insert into ouf_onboarding.row_model_catalog_event(tenant_id,event_id,request_hash)
        values (:t,:id,:h) on conflict do nothing
        """).param("t",tenant).param("id",id).param("h",hash).update();
    return db.sql("""
        select completed from ouf_onboarding.row_model_catalog_event
        where tenant_id=:t and event_id=:id and request_hash=:h
        """).param("t",tenant).param("id",id).param("h",hash).query(Boolean.class)
        .optional().orElseThrow(RowModelArchive::stale);
  }

  public void notifiedSuccessfully(String tenant, String id, String hash) {
    if (db.sql("""
        update ouf_onboarding.row_model_catalog_event set completed=true
        where tenant_id=:t and event_id=:id and request_hash=:h
        """).param("t",tenant).param("id",id).param("h",hash).update()!=1) throw stale();
  }

  public Event read(String tenant, Scope scope, Integer version) {
    return find(tenant,scope,version).orElseThrow(() -> failure(HttpStatus.NOT_FOUND,"ROW_NOT_FOUND",false));
  }

  private Optional<Event> find(String tenant, Scope scope, Integer version) {
    return db.sql("""
        select version,event_id,recorded_at,request_hash,material,material_hash,actor,auth_context
        from ouf_onboarding.row_model_history where tenant_id=:t and analysis_id=:a and practice_id=:p
        and (cast(:v as integer) is null or version=:v) order by version desc limit 1
        """).param("t",tenant).param("a",scope.analysisId()).param("p",scope.practiceRef())
        .param("v",version,java.sql.Types.INTEGER).query((rs,i) -> {
          var material = parse(rs.getString("material").getBytes(StandardCharsets.UTF_8));
          if (!hash(material).equals(rs.getString("material_hash"))) throw new IllegalStateException("ROW_INTEGRITY");
          return new Event(rs.getInt("version"),rs.getObject("event_id",UUID.class),
              rs.getTimestamp("recorded_at").toInstant(),rs.getString("request_hash"),material,rs.getString("actor"),rs.getString("auth_context"));
        }).optional();
  }

  void reject(PrincipalContext actor,RowIntent intent,String code) {
    if (intent!=null) intent.reject(db,actor,code);
  }

  void reserve(PrincipalContext actor,Scope scope,RowIntent intent) { intent.reserve(db,actor,scope); }

  Optional<RowIntent.Stored> intent(PrincipalContext actor,RowIntent intent,UUID analysis) {
    return intent.lookup(db,actor,analysis);
  }

  @Transactional
  public Event append(PrincipalContext actor, Scope scope, int expected, UUID id, String requestHash,
                      Function<Event,ObjectNode> transition) {
    return append(actor,scope,expected,id,requestHash,transition,null);
  }

  @Transactional
  public Event append(PrincipalContext actor, Scope scope, int expected, UUID id, String requestHash,
                      Function<Event,ObjectNode> transition,RowIntent intent) {
    // All external reads happen before this transaction. Share the selection fence with v1.
    ConversationLock.acquire(db,"practice:" + scope.practiceRef());
    String tenant = actor.tenantId();
    var prior = find(tenant,scope,null).orElse(null);
    int current = prior == null ? 0 : prior.version();
    if (expected < 0 || current == Integer.MAX_VALUE) throw stale();
    if (current != expected) {
      if (prior != null && current == expected+1 && requestHash.equals(prior.requestHash())) return prior;
      throw stale();
    }
    var next = transition.apply(prior);
    if (prior != null && prior.material().equals(next)) return prior;
    SourceApiService.checkRowMetadata(next);
    var material = canonical(next);
    require(material.getBytes(StandardCharsets.UTF_8).length <= MAX_BYTES, "ROW_SIZE");
    int count = db.sql("""
        insert into ouf_onboarding.row_model_history
          (tenant_id,analysis_id,practice_id,version,actor,auth_context,event_id,request_hash,material,material_hash)
        values (:t,:a,:p,:v,:actor,:context,:id,:request,:data,:hash) on conflict do nothing
        """).param("t",tenant).param("a",scope.analysisId()).param("p",scope.practiceRef())
        .param("v",expected+1).param("actor",actor.subjectId()).param("context",actor.authenticationContextRef())
        .param("id",id).param("request",requestHash).param("data",material).param("hash",hash(next)).update();
    if (count != 1) throw stale();
    if (intent!=null) intent.committed(db,actor,id);
    return read(tenant,scope,expected+1);
  }

  static RuntimeException stale() {
    return failure(HttpStatus.CONFLICT,"ROW_STALE_VERSION",false);
  }
}
