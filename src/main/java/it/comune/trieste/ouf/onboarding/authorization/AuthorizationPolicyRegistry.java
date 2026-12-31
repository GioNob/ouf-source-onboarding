package it.comune.trieste.ouf.onboarding.authorization;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.AuthorizationDecision;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class AuthorizationPolicyRegistry {
  private final JdbcClient db;
  private final ObjectMapper json;
  private final CanonicalHash canonicalHash;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private RowAuthority rowOwner;
  @org.springframework.beans.factory.annotation.Autowired
  private CsvDraftRule csvRule;
  @org.springframework.beans.factory.annotation.Autowired
  private CsvExecutionRule executionRule;
  @org.springframework.beans.factory.annotation.Autowired
  private CsvRowAuthority csvOwner;

  private long revocationSkewMs=AnalysisMandateSettings.DEFAULT_SKEW_MS;

  // Row control also runs when the analysis mandate bean is disabled.
  @org.springframework.beans.factory.annotation.Value("${ouf.authorization.analysis-mandate.clock-skew-ms:"
      +AnalysisMandateSettings.DEFAULT_SKEW_MS+"}")
  void revocationSkew(long ms) {
    revocationSkewMs=AnalysisMandateSettings.checkedSkew(ms);
  }

  public RowAuthority.RevocationTime revocationTime() {
    return new RowAuthority.RevocationTime(Instant.now(),revocationSkewMs);
  }

  @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.row-model.ingestion-client:}")
  private String ingestionClient;
  @org.springframework.beans.factory.annotation.Value("${ouf.onboarding.row-model.udp-client:}")
  private String udpClient;

  private MappingReader configured(String client) {
    return MappingReader.configured(client,ingestionClient,udpClient);
  }

  static it.comune.trieste.ouf.onboarding.domain.DomainFailure unavailable() {
    return new it.comune.trieste.ouf.onboarding.domain.DomainFailure(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
        "CSV_POLICY_UNAVAILABLE","Verifica dei permessi in attesa",Map.of("retryable",true,"retryAfter",5));
  }

  private PolicyBundle executionPolicy(ActiveBundle pointer) {
    try { return load(pointer.bundleId(),pointer.version()); }
    catch(IllegalStateException | org.springframework.dao.DataAccessException unreadable) { throw unavailable(); }
  }

  @Transactional(noRollbackFor=SecurityException.class)
  public Optional<Instant> requireExecution(PrincipalContext actor,String source,String capability) {
    if(actor.actorType()!=PrincipalContext.ActorType.SERVICE ||
        !actor.scopes().equals(java.util.Set.of(CsvExecutionRule.scope(capability)))) throw new SecurityException();
    db.sql("select version from ouf_authorization.active_policy_bundle where singleton_key for share")
        .query(Long.class).optional().orElseThrow(SecurityException::new);
    var resource=CsvExecutionRule.resource(actor.tenantId(),source,capability);
    return check(actor,resource,capability,capability.endsWith(".read")?"READ":"COMMAND",Instant.now(),null,false,true)
        .requireAllowed();
  }

  /** An ordinary permission, outside the closed CSV rule. The attributes are the ones that UDP checks again. */
  @Transactional(noRollbackFor=SecurityException.class)
  public void requireUdpRead(PrincipalContext actor,String source,String capability) {
    if(actor.actorType()!=PrincipalContext.ActorType.SERVICE || !actor.scopes().equals(java.util.Set.of(capability))
        || source==null || source.isBlank()) throw new SecurityException();
    db.sql("select version from ouf_authorization.active_policy_bundle where singleton_key for share")
        .query(Long.class).optional().orElseThrow(SecurityException::new);
    var resource=new ResourceContext("source",source,actor.tenantId(),null,Map.of("module","UDP","sourceRef",source));
    if(!evaluate(actor,resource,capability,"READ",Instant.now(),null).allowed()) throw new SecurityException();
  }

  /** Both consumers may ask for the candidate. Only UDP may authorize an installation or promotion. */
  @Transactional(noRollbackFor=SecurityException.class)
  public void requireUdpCandidate(PrincipalContext actor,String source,String capability) {
    requireExecution(actor,source,capability);
    var pointer=active().orElseThrow(AuthorizationPolicyRegistry::unavailable);
    var prefix=executionRule.prefix(actor.tenantId());
    if(MappingReader.UDP.readers(prefix,executionPolicy(pointer).grants()).stream()
        .noneMatch(g->actor.servicePrincipalId().equals(g.servicePrincipalId()))) throw new SecurityException();
  }

  @Transactional(noRollbackFor=SecurityException.class)
  public Optional<Instant> requirePeriodicCandidate(PrincipalContext actor,String source,String capability) {
    if(!actor.scopes().equals(java.util.Set.of(capability))) throw new SecurityException();
    db.sql("select version from ouf_authorization.active_policy_bundle where singleton_key for share")
        .query(Long.class).optional().orElseThrow(AuthorizationPolicyRegistry::unavailable);
    requirePeriodicReader(actor,source,MappingReader.UDP);
    var resource=new ResourceContext("source",source,actor.tenantId(),null,Map.of("module","ONBOARDING","sourceRef",source));
    return check(actor,resource,capability,"READ",Instant.now(),null,false,false).requireAllowed();
  }

  public CurrentRead csvRoleRead(String tenant,String source,String ref,MappingReader role) {
    return csvRoleRead(tenant,source,ref,role,null);
  }

  public CurrentRead csvRoleRead(String tenant,String source,String ref,MappingReader role,UUID preparing) {
    var pointer=active().orElseThrow(AuthorizationPolicyRegistry::unavailable);
    var examined=examine(tenant,source,ref,role,pointer,executionPolicy(pointer),preparing);
    return new CurrentRead(examined.actor(),examined.proof().orElseThrow(SecurityException::new));
  }

  public CurrentRead csvRead(String tenant,String source,String ref,String reader) {
    var actor=csvOwner.periodicPrincipal(tenant,source,ref,reader);
    return new CurrentRead(actor,csvOwner.read(actor,source,ref));
  }

  @Transactional(propagation=org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  public AuthorizationDecision csvMapping(PrincipalContext actor,String source,String ref) {
    if(actor.actorType()!=PrincipalContext.ActorType.SERVICE ||
        !actor.scopes().equals(java.util.Set.of(CsvExecutionRule.READ))) throw new SecurityException();
    lockReader(source);
    var resource=CsvExecutionRule.resource(actor.tenantId(),source,CsvExecutionRule.READ);
    return evaluate(actor,resource,CsvExecutionRule.READ,"READ",Instant.now(),ref,false,true);
  }

  public AuthorizationPolicyRegistry(JdbcClient db, ObjectMapper json, CanonicalHash canonicalHash) {
    this.db = db;
    this.json = json;
    this.canonicalHash = canonicalHash;
  }

  @Transactional
  public PublishedBundle publish(PolicyBundle bundle, String publishedBy) {
    require(publishedBy, "publishedBy");
    CapabilityRevision.requirePublishable(bundle);
    try {
      String payload = json.writeValueAsString(bundle);
      String hash = canonicalHash.of(bundle);
      int inserted = db.sql("""
          insert into ouf_authorization.policy_bundle(bundle_id,version,published_at,published_by,content_hash,bundle_payload)
          values(:id,:version,:publishedAt,:publishedBy,:hash,cast(:payload as jsonb))
          on conflict(bundle_id,version) do nothing
          """)
          .param("id", bundle.bundleId())
          .param("version", bundle.version())
          .param("publishedAt", Timestamp.from(bundle.publishedAt()))
          .param("publishedBy", publishedBy)
          .param("hash", hash)
          .param("payload", payload)
          .update();
      if (inserted == 0) {
        String existing = db.sql("select content_hash from ouf_authorization.policy_bundle where bundle_id=:id and version=:version")
            .param("id", bundle.bundleId()).param("version", bundle.version()).query(String.class).single();
        if (!hash.equals(existing)) {
          throw new IllegalStateException("policy bundle version already exists with different content");
        }
      }
      return new PublishedBundle(bundle.bundleId(), bundle.version(), hash, inserted == 1);
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new IllegalStateException("policy bundle serialization failed", e);
    }
  }

  @Transactional
  public ActiveBundle activate(String bundleId, long version) {
    db.sql("select pg_advisory_xact_lock(741093)").query(Object.class).single();
    require(bundleId, "bundleId");
    CapabilityRevision.requirePublishable(load(bundleId, version));
    db.sql("""
        insert into ouf_authorization.active_policy_bundle(singleton_key,bundle_id,version,activated_at)
        values(true,:id,:version,transaction_timestamp())
        on conflict(singleton_key) do update set bundle_id=excluded.bundle_id,version=excluded.version,activated_at=excluded.activated_at
        """)
        .param("id", bundleId).param("version", version).update();
    // A failed confirmation must leave the new pointer in place, even after a PostgreSQL statement error.
    if (executionRule!=null && csvOwner!=null && executionRule.enabled)
      isolatedConfirmation(this::confirmCsvReads);
    return active().orElseThrow();
  }

  @Transactional
  public ActiveBundle publishAndActivate(PolicyBundle bundle, String publishedBy) {
    publish(bundle, publishedBy);
    return activate(bundle.bundleId(), bundle.version());
  }

  private record Read(UUID event,String source,String ref,String grant,Instant until,MappingReader role) {}

  // Same connection and policy lock. Without a savepoint even a caught JDBC exception aborts the transaction.
  private int isolatedConfirmation(java.util.function.IntSupplier work) {
    db.sql("savepoint read_confirmation").update();
    try {
      return work.getAsInt();
    } catch (RuntimeException failure) {
      db.sql("rollback to savepoint read_confirmation").update();
      org.slf4j.LoggerFactory.getLogger(AuthorizationPolicyRegistry.class)
          .warn("READ_CONFIRMATION_CLOSED cause={}",failure.getClass().getSimpleName());
      return 0;
    } finally {
      db.sql("release savepoint read_confirmation").update();
    }
  }

  /**
   * Evaluates again, under the active policy, the latest reading decisions of the CSV runs. Where the same
   * role permits the reading for the whole period, the original decision stays valid. Otherwise
   * nothing is written: the run finds no valid decision and stops having effects. Confirm a pending renewal too, so it can
   * still be delivered with its original number, bytes and deadline.
   */
  @Transactional
  public int confirmCsvReads() {
    if (executionRule==null || csvOwner==null || !executionRule.enabled) return 0;
    if (db.sql("select version from ouf_authorization.active_policy_bundle where singleton_key for share")
        .query(Long.class).optional().isEmpty()) return 0;
    String tenant=executionRule.tenant;
    var pointer=active().orElseThrow();
    var pending=db.sql("""
        select event_id,source_id,bundle_ref,grant_ref,fresh_until,reader_role
        from ouf_onboarding.row_pending_read_confirmation
        where tenant_id=:t and starts_with(grant_ref,:rule) order by event_id
        """).param("t",tenant).param("rule",executionRule.prefix(tenant))
        .query((r,i)->new Read(r.getObject(1,UUID.class),r.getString(2),r.getString(3),r.getString(4),
            r.getTimestamp(5).toInstant(),MappingReader.valueOf(r.getString(6)))).list();
    if (pending.isEmpty()) return 0;
    var bundle=executionPolicy(pointer);
    int confirmed=0;
    for (var read:pending) {
      confirmed+=isolatedConfirmation(()->{
        var checked=examine(tenant,read.source(),read.ref(),read.role(),pointer,bundle);
        if(checked.proof().isEmpty() || checked.proof().get().expiresAt().isBefore(read.until())
            || MappingReader.ofGrant(executionRule.prefix(tenant),read.grant())!=read.role()) return 0;
        return confirm(read.event(),pointer,checked);
      });
    }
    return confirmed;
  }

  private int confirm(UUID event,ActiveBundle pointer,Examined checked) {
    return db.sql("""
          insert into ouf_onboarding.csv_read_confirmation(event_id,bundle_id,bundle_version,decision_id)
          values(:e,:b,:v,:d) on conflict(event_id,bundle_id,bundle_version) do nothing
          """).param("e",event).param("b",pointer.bundleId()).param("v",pointer.version())
          .param("d",audit(checked.actor(),CsvExecutionRule.READ,"READ",checked.at(),checked.decision())).update();
  }

  // The caller writes the next decision of an installed mapping before anything else can change the permission.
  @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
  public ActiveBundle lockCsvSource(String source) {
    lockReader(source);
    return active().orElseThrow();
  }

  /** Validity of the permission at this instant, or empty if it has been removed. Unverifiable is neither. */
  public Optional<Instant> csvReadUntil(String source,String ref) {
    return udpRead(source,ref).proof().map(RowAuthority.ReadProof::expiresAt);
  }

  private record Examined(PrincipalContext actor,Instant at,AuthorizationDecision decision,Optional<RowAuthority.ReadProof> proof) {}

  private Examined udpRead(String source,String ref) {
    String tenant=executionRule.tenant;
    var pointer=active().orElseThrow(AuthorizationPolicyRegistry::unavailable);
    var bundle=executionPolicy(pointer);
    if(!executionRule.view(tenant,bundle).isEmpty())
      return examine(tenant,source,ref,MappingReader.UDP,pointer,bundle);
    // Explicit removal of the entire rule. No current slot exists to name in the refusal audit.
    var actor=csvOwner.reader(tenant,executionRule.configuredUdp());
    var now=Instant.now();
    var decision=AuthorizationPolicy.evaluate(executionRule.scoped(bundle,tenant),actor,
        CsvExecutionRule.resource(tenant,source,CsvExecutionRule.READ),CsvExecutionRule.READ,"READ",now);
    return new Examined(actor,now,decision,Optional.empty());
  }

  private Examined examine(String tenant,String source,String ref,MappingReader role,ActiveBundle pointer,PolicyBundle bundle) {
    return examine(tenant,source,ref,role,pointer,bundle,null);
  }

  private Examined examine(String tenant,String source,String ref,MappingReader role,ActiveBundle pointer,
                           PolicyBundle bundle,UUID preparing) {
    var scoped=executionRule.scoped(bundle,tenant);
    var resource=CsvExecutionRule.resource(tenant,source,CsvExecutionRule.READ);
    var now=Instant.now();
    Examined denied=null;
    for(var grant:role.readers(executionRule.prefix(tenant),scoped.grants())) {
      var client=grant.servicePrincipalId();
      var actor=csvOwner.reader(tenant,client);
      var decision=AuthorizationPolicy.evaluate(scoped,actor,resource,CsvExecutionRule.READ,"READ",now);
      var revoked=revocation(tenant,source,client);
      if(revoked.isPresent()) decision=revoked.get().decision(pointer);
      if(!decision.allowed()) {
        denied=new Examined(actor,now,decision,Optional.empty());
        continue;
      }
      var proof=csvOwner.read(actor,source,ref,preparing).bounded(now,null);
      if(!grant.grantId().equals(proof.grant()) || !proof.expiresAt().isAfter(now)
          || !proves(scoped,proof,actor,resource,CsvExecutionRule.READ,"READ",now)) throw new SecurityException();
      return new Examined(actor,now,decision,Optional.of(proof));
    }
    if(denied==null) throw new SecurityException(); // Incomplete template is not proof of withdrawal.
    return denied;
  }

  /** Writes the decision that follows {@code prior}. False: the permission is missing and the data will be hidden. */
  @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
  public boolean renewCsvRead(UUID prior,String source,String ref,java.time.Duration closing,
                              java.time.Duration skew) {
    return renewCsvRead(prior,source,ref,closing,skew,false);
  }

  @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
  public boolean renewCsvRead(UUID prior,String source,String ref,java.time.Duration closing,
                              java.time.Duration skew,boolean hide) {
    return renew(prior,source,udpRead(source,ref),closing,skew,hide,MappingReader.UDP);
  }

  private boolean renew(UUID prior,String source,Examined read,java.time.Duration closing,java.time.Duration skew,boolean hide,MappingReader role) {
    boolean allowed=!hide && read.proof().isPresent();
    var until=allowed?read.proof().orElseThrow().bounded(read.at().minus(skew),null).expiresAt():read.at().plus(closing);
    if (!allowed) {
      // A lost successor has a deadline too, but only the last ACK proves what UDP can still show.
      var shown=db.sql("""
          select e.fresh_until from ouf_onboarding.row_control_event p
          join ouf_onboarding.row_control_event e on
            (e.tenant_id,e.source_id,e.producer,e.stream)=(p.tenant_id,p.source_id,p.producer,p.stream)
          join ouf_onboarding.row_control_delivery d on d.event_id=e.event_id and d.recipient='UDP' and d.state='ACK'
          where p.event_id=:prior and e.sequence<=p.sequence order by e.sequence desc limit 1
          """).param("prior",prior).query((r,i)->r.getTimestamp(1).toInstant()).optional().orElseThrow(SecurityException::new);
      if (shown.isBefore(until)) until=shown;
      if (read.proof().isPresent() && read.proof().get().expiresAt().isBefore(until)) until=read.proof().get().expiresAt();
      if (!until.isAfter(read.at())) return false;
    }
    int inserted=db.sql("""
        insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,operation,stream,
          sequence,version_id,authority_version,decision_ref,allowed,effective_at,fresh_until,grant_ref,grant_revision,
          renewal,closing)
        select :id,tenant_id,source_id,bundle_ref,producer,operation,stream,sequence+1,version_id,authority_version+1,
          :decision,true,:at,:until,:grant,:revision,true,:closing
        from ouf_onboarding.row_control_event where event_id=:prior and source_id=:s and operation='MAPPING_READ'
          and stream=ouf_onboarding.row_read_stream(bundle_ref,:role)
        """).param("role",role.name()).param("id",audit(read.actor(),CsvExecutionRule.READ,"READ",read.at(),read.decision()))
        .param("decision",read.decision().decisionRef()).param("at",Timestamp.from(read.at().minus(skew)))
        .param("until",Timestamp.from(until))
        .param("grant",read.proof().map(RowAuthority.ReadProof::grant).orElse(null),java.sql.Types.VARCHAR)
        .param("revision",read.proof().map(RowAuthority.ReadProof::revision).orElse(null),java.sql.Types.BIGINT)
        .param("closing",!allowed).param("prior",prior).param("s",source).update();
    if(inserted!=1) throw new SecurityException();
    return allowed;
  }

  /** Read-only visibility preview. The actual command evaluates and audits again under the policy lock. */
  public boolean permitted(PrincipalContext actor,ResourceContext resource,String capability,String operation) {
    var policy=active().orElseThrow(SecurityException::new);
    return AuthorizationPolicy.evaluate(load(policy.bundleId(),policy.version()),actor,resource,
        capability,operation,Instant.now()).allowed();
  }

  public Optional<ActiveBundle> active() {
    return db.sql("select bundle_id,version,activated_at from ouf_authorization.active_policy_bundle where singleton_key=true")
        .query((rs, rowNum) -> new ActiveBundle(rs.getString("bundle_id"), rs.getLong("version"), rs.getTimestamp("activated_at").toInstant()))
        .optional();
  }

  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY,
      noRollbackFor = AnalysisMandate.Failure.class)
  public PolicyBundle lockMandatePolicy() {
    // Read the pointer first: an activation may have committed while FOR SHARE waited.
    var active = db.sql("select bundle_id, version from ouf_authorization.active_policy_bundle where singleton_key for share")
        .query((rs, n) -> new ActiveBundle(rs.getString(1), rs.getLong(2), null))
        .optional().orElseThrow(() -> new AnalysisMandate.Failure(AnalysisMandate.Error.CURRENT_RIGHTS_UNAVAILABLE));
    var bundle = load(active.bundleId(), active.version());
    String hash = db.sql("select content_hash from ouf_authorization.policy_bundle where bundle_id=? and version=?")
        .param(active.bundleId()).param(active.version()).query(String.class).single();
    AnalysisMandate.require(active.bundleId().equals(bundle.bundleId()) && active.version() == bundle.version()
        && hash.equals(canonicalHash.of(bundle)), AnalysisMandate.Error.POLICY_CHANGED);
    return bundle;
  }

  /** The active policy still grants what the person had when the mandate was recorded. The caller has locked it. */
  public boolean keepsMandate(String policyHash, Instant issued, String tenant, String subject, java.util.List<String> operations) {
    var active = active().orElseThrow(SecurityException::new);
    // The caller does not know the roles of the person.
    var change = mandateChange(active, () -> load(active.bundleId(), active.version()), policyHash, issued, Instant.now(),
        tenant, subject, null, operations);
    return change.continuity() == LocalMandatePolicy.Continuity.SAME || change.continuity() == LocalMandatePolicy.Continuity.KEPT;
  }

  LocalMandatePolicy.Change mandateChange(PolicyBundle active, AnalysisMandate.Row row, Instant at, java.util.List<String> roles) {
    return mandateChange(new ActiveBundle(active.bundleId(), active.version(), null), () -> active, row.policyBundleHash(),
        Instant.ofEpochMilli(row.issuedAtMs()), at, row.binding().tenant(), row.binding().subject(), roles, row.operations());
  }

  private LocalMandatePolicy.Change mandateChange(ActiveBundle active, java.util.function.Supplier<PolicyBundle> current,
      String policyHash, Instant issued, Instant at, String tenant, String subject, java.util.List<String> roles,
      java.util.List<String> operations) {
    record Version(String id, long number) {}
    var found = db.sql("select bundle_id, version from ouf_authorization.policy_bundle where content_hash=:h limit 1")
        .param("h", "sha256:" + policyHash).query((rs, n) -> new Version(rs.getString(1), rs.getLong(2))).optional();
    if (found.isEmpty()) return new LocalMandatePolicy.Change(LocalMandatePolicy.Continuity.UNKNOWN, null);
    var then = found.get();
    if (then.id().equals(active.bundleId()) && then.number() == active.version())
      return new LocalMandatePolicy.Change(LocalMandatePolicy.Continuity.SAME, null);
    PolicyBundle recorded;
    try {
      recorded = load(then.id(), then.number());
    } catch (IllegalStateException unreadable) {
      return new LocalMandatePolicy.Change(LocalMandatePolicy.Continuity.UNKNOWN, null);
    }
    if (!canonicalHash.of(recorded).equals("sha256:" + policyHash))
      return new LocalMandatePolicy.Change(LocalMandatePolicy.Continuity.UNKNOWN, null);
    return new LocalMandatePolicy.Change(LocalMandatePolicy.keeps(recorded, issued, current.get(), at, tenant, subject, roles, operations)
        ? LocalMandatePolicy.Continuity.KEPT : LocalMandatePolicy.Continuity.REDUCED, recorded);
  }

  public PolicyBundle load(String bundleId, long version) {
    String payload = db.sql("select bundle_payload::text from ouf_authorization.policy_bundle where bundle_id=:id and version=:version")
        .param("id", bundleId).param("version", version).query(String.class).single();
    try {
      return json.readValue(payload, PolicyBundle.class);
    } catch (Exception e) {
      throw new IllegalStateException("stored policy bundle decode failed", e);
    }
  }

  // Match Semantic's receipt read. Leave DENY applicability to the ordinary evaluator.
  static PolicyBundle adoptionPolicy(PolicyBundle bundle,String analysis) {
    var grants=bundle.grants().stream().filter(g->{
      var c=g.constraints();
      if (!"ouf.semantic.discovery.adopt".equals(g.capabilityId()) || c==null) return false;
      if ("DENY".equals(c.effect())) return true;
      if (!"semantic.proposalcommand".equals(c.resourceType())) return false;
      return c.resourceId()!=null ? analysis.equals(c.resourceId())
          : Map.of("module","SEMANTIC").equals(c.resourceAttributes());
    }).toList();
    return new PolicyBundle(bundle.bundleId(),bundle.version(),bundle.publishedAt(),bundle.capabilities(),grants);
  }

  @Transactional
  public AuthorizationDecision authorizeActive(
      PrincipalContext principal,
      ResourceContext resource,
      String capabilityId,
      String operation,
      Instant now) {
    return evaluate(principal, resource, capabilityId, operation, now, null);
  }

  @Transactional
  public void requireCsv(PrincipalContext actor,String source,String capability) {
    if (actor.actorType()!=PrincipalContext.ActorType.SERVICE || !actor.scopes().equals(java.util.Set.of(capability)))
      throw new SecurityException();
    // Serialize the final decision with activation, including revocation, until the caller commits.
    db.sql("select version from ouf_authorization.active_policy_bundle where singleton_key for share")
        .query(Long.class).optional().orElseThrow(SecurityException::new);
    var resource=CsvDraftRule.resource(actor.tenantId(),source,capability);
    var decision=evaluate(actor,resource,capability,capability.endsWith(".read")?"READ":"COMMAND",Instant.now(),null,true,false);
    if (!decision.allowed()) throw new SecurityException();
  }

  // The caller applies the denial after this independent audit transaction commits.
  @Transactional(propagation=org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  public AuthorizationDecision authorizeMappingRead(PrincipalContext principal, ResourceContext resource, String ref) {
    if (principal.actorType()!=PrincipalContext.ActorType.SERVICE || ref==null || ref.isBlank())
      throw new SecurityException();
    lockReader(resource.attributes().get("sourceRef"));
    return evaluate(principal,resource,"ouf.onboarding.configuration.read","READ",Instant.now(),ref);
  }

  private void lockReader(String source) {
    db.sql("select bundle_id from ouf_authorization.active_policy_bundle where singleton_key for share")
        .query(String.class).optional().orElseThrow(AuthorizationPolicyRegistry::unavailable);
    db.sql("select source_id from ouf_onboarding.source where source_id=:s for update")
        .param("s",source).query(String.class).single();
  }

  /** Read an actual MAPPING_READ verdict, never evaluate with the C1 transport scope as a data grant. */
  public record ReaderAudit(UUID id,String subject,MappingReader role,String grant,long revision) {}
  public record CurrentRead(PrincipalContext principal,RowAuthority.ReadProof proof) {}

  PolicyBundle periodicPolicy() {
    try { return executionPolicy(active().orElseThrow(AuthorizationPolicyRegistry::unavailable)); }
    catch (org.springframework.dao.DataAccessException unavailable) { throw unavailable(); }
  }

  public boolean periodicSource(String tenant,String source) {
    return db.sql("select exists(select from ouf_onboarding.row_periodic_preflight where tenant_id=:t and source_id=:s)")
        .param("t",tenant).param("s",source).query(Boolean.class).single();
  }

  /** Role membership is distinct from permission to perform the requested operation. */
  public void requirePeriodicReader(PrincipalContext actor,String source,MappingReader expected) {
    if(actor.actorType()!=PrincipalContext.ActorType.SERVICE) throw new SecurityException();
    var role=PeriodicRowAuthority.role(actor.tenantId(),periodicPolicy(),actor.servicePrincipalId());
    if (expected!=null && role!=expected || revocation(actor.tenantId(),source,actor.servicePrincipalId()).isPresent())
      throw new SecurityException();
  }

  public CurrentRead periodicRoleRead(String tenant,String source,String ref,MappingReader role) {
    var policy=periodicPolicy();
    for(var grant:PeriodicRowAuthority.members(tenant,policy,role)) {
      var client=grant.servicePrincipalId();
      if (revocation(tenant,source,client).isPresent()) continue;
      try {
        if (PeriodicRowAuthority.role(tenant,policy,client)==role) return currentRead(tenant,source,ref,client);
      } catch(SecurityException absent) { /* Another authorized slot can serve during overlap. */ }
    }
    throw unavailable();
  }

  public CurrentRead currentRead(String tenant,String source,String ref,String reader) {
    if (rowOwner==null || rowOwner instanceof CsvRowAuthority) throw unavailable();
    if (org.springframework.transaction.support.TransactionSynchronizationManager
        .isActualTransactionActive()) throw new SecurityException();
    var actor=rowOwner.periodicPrincipal(tenant,source,ref,reader);
    if (actor==null || actor.actorType()!=PrincipalContext.ActorType.SERVICE || !tenant.equals(actor.tenantId())
        || !reader.equals(actor.servicePrincipalId())) throw new SecurityException();
    return new CurrentRead(actor,rowOwner.read(actor,source,ref));
  }

  public ReaderAudit periodicReader(String tenant,String source,String ref,MappingReader role,Instant until) {
    return periodicReader(tenant,source,ref,role,until,null);
  }

  public ReaderAudit periodicReader(String tenant,String source,String ref,MappingReader role,Instant until,UUID pinned) {
    if (rowOwner==null || role==null) throw new SecurityException();
    var rows=db.sql("""
        select e.event_id,e.grant_ref,e.grant_revision,a.subject_id,a.service_principal_id
        from ouf_onboarding.row_live_decision e
        join ouf_authorization.authorization_decision_audit a on a.decision_id=e.event_id
        where e.tenant_id=:t and e.source_id=:s and e.bundle_ref=:ref and e.operation='MAPPING_READ'
          and (cast(:pin as uuid) is null and not e.renewal or e.event_id=:pin)
          and e.stream=ouf_onboarding.row_read_stream(e.bundle_ref,:role) and e.fresh_until>=:until
          and (a.decided_at=e.effective_at or e.renewal and a.decided_at=e.effective_at+interval '5 seconds')
          and not exists(select from ouf_onboarding.row_control_event v where v.tenant_id=e.tenant_id
            and v.source_id=e.source_id and v.stream=e.stream and not v.allowed)
          and exists(select from ouf_onboarding.row_control_delivery d where d.event_id=e.event_id
            and d.recipient='UDP' and d.state='ACK')
        """).param("t",tenant).param("s",source).param("ref",ref).param("role",role.name())
        .param("pin",pinned,java.sql.Types.OTHER).param("until",Timestamp.from(until)).query().listOfRows();
    if (rows.size()!=1) throw new SecurityException();
    var row=rows.getFirst();
    // The local policy attests the service id, while a bearer may have a different token subject.
    var identity=rowOwner instanceof PeriodicRowAuthority?"service_principal_id":"subject_id";
    return new ReaderAudit((UUID)row.get("event_id"),(String)row.get(identity),role,
        (String)row.get("grant_ref"),((Number)row.get("grant_revision")).longValue());
  }

  /**
   * Until when a periodic reader keeps the permission already recorded for it, at this instant. Empty: the policy has
   * removed it, which is recorded for the consumers. Anything that proves neither is a wait. The caller holds the
   * active-policy and source locks.
   */
  @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
  public Optional<Instant> periodicReadUntil(CurrentRead read,String tenant,String source,String ref,MappingReader role) {
    return periodicRead(read,tenant,source,ref,role).flatMap(Examined::proof).map(RowAuthority.ReadProof::expiresAt);
  }

  public record PeriodicLimits(Instant ingestion,Instant udp) {}

  // Evaluate both roles inside one transaction boundary. Drift for one reader must not mark the
  // transaction rollback-only before a verified denial for the other reader can be committed.
  @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
  public Optional<PeriodicLimits> periodicLimits(CurrentRead ingestion,CurrentRead udp,String tenant,String source,String ref) {
    // The local policy alone can prove removal of the last slot. Missing IAM with a current slot is a wait.
    if (ingestion==null && removed(tenant,source,ref,MappingReader.INGESTION_RUNTIME)
        || udp==null && removed(tenant,source,ref,MappingReader.UDP)) return Optional.empty();
    Instant i=null,u=null;
    if (ingestion!=null) {
      try {
        var end=periodicReadUntil(ingestion,tenant,source,ref,MappingReader.INGESTION_RUNTIME);
        if (end.isEmpty()) return Optional.empty();
        i=end.get();
      } catch (SecurityException | IllegalArgumentException drift) {
        // UDP may still give a definitive answer.
      }
    }
    if (udp!=null) {
      var end=periodicReadUntil(udp,tenant,source,ref,MappingReader.UDP);
      if (end.isEmpty()) return Optional.empty();
      u=end.get();
    }
    if (i==null || u==null) throw new SecurityException();
    return Optional.of(new PeriodicLimits(i,u));
  }

  private boolean removed(String tenant,String source,String ref,MappingReader role) {
    var pointer=active().orElseThrow(AuthorizationPolicyRegistry::unavailable);
    var policy=executionPolicy(pointer);
    var now=Instant.now();
    if (PeriodicRowAuthority.members(tenant,policy,role).stream()
        .anyMatch(g->!now.isBefore(g.validFrom()) && now.isBefore(g.validUntil()))) return false;
    var id=UUID.randomUUID();
    var prior=db.sql("""
        insert into ouf_authorization.authorization_decision_audit(decision_id,decision_ref,bundle_id,
          bundle_version,tenant_id,subject_id,service_principal_id,capability_id,operation,allowed,
          decision_code,authentication_context_ref,decided_at)
        select :id,:decision,:bundle,:version,:t,a.subject_id,a.service_principal_id,a.capability_id,
          'READ',false,'ROLE_REMOVED',a.authentication_context_ref,:now
        from ouf_onboarding.row_control_event e
        join ouf_authorization.authorization_decision_audit a on a.decision_id=e.event_id and a.allowed
        where e.tenant_id=:t and e.source_id=:s and e.bundle_ref=:r and e.allowed
          and e.stream=ouf_onboarding.row_read_stream(:r,:role) and starts_with(e.grant_ref,:prefix)
          and not exists(select from ouf_onboarding.row_control_event v where v.bundle_ref=:r and not v.allowed)
        order by e.sequence desc limit 1 returning service_principal_id
        """).param("t",tenant).param("s",source).param("r",ref).param("role",role.name())
        .param("id",id).param("decision","removed:"+id).param("bundle",pointer.bundleId())
        .param("version",pointer.version()).param("now",Timestamp.from(now))
        .param("prefix",PeriodicRowAuthority.namespace(tenant)).query(String.class).optional();
    if (prior.isEmpty()) return false;
    deny(id,ref,prior.get(),source,role);
    return true;
  }

  /** Writes the decision that follows {@code prior}. False: the permission has been removed, and the refusal recorded. */
  @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
  public boolean renewPeriodicRead(UUID prior,CurrentRead read,String tenant,String source,String ref,MappingReader role,
                                   java.time.Duration skew) {
    return periodicRead(read,tenant,source,ref,role)
        .map(now->renew(prior,source,now,java.time.Duration.ZERO,skew,false,role)).orElse(false);
  }

  /** The caller has locked the source and retained a verified, current CHECK pair under its reservation. */
  @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
  public void firstPeriodicReads(CurrentRead ingestion,CurrentRead udp,String tenant,String source,String ref) {
    for(var role:MappingReader.values()) {
      var checked=periodicRead(role==MappingReader.UDP?udp:ingestion,tenant,source,ref,role);
      if (checked.isEmpty()) return;
      var read=checked.get();
      var proof=read.proof().orElseThrow(SecurityException::new);
      if (db.sql("select exists(select from ouf_onboarding.row_control_event where bundle_ref=:r "
          +"and stream=ouf_onboarding.row_read_stream(:r,:role))")
          .param("r",ref).param("role",role.name()).query(Boolean.class).single()) continue;
      UUID id=audit(read.actor(),CsvExecutionRule.READ,"READ",read.at(),read.decision());
      if (db.sql("""
          insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,
            operation,stream,sequence,version_id,authority_version,decision_ref,allowed,effective_at,
            fresh_until,grant_ref,grant_revision)
          select :id,tenant_id,source_id,bundle_ref,'AUTHORIZATION','MAPPING_READ',
            ouf_onboarding.row_read_stream(bundle_ref,:role),1,onboarding_version_id,1,:decision,true,:at,:expiry,:grant,:revision
          from ouf_onboarding.row_periodic_lifecycle
          where tenant_id=:t and source_id=:s and bundle_ref=:ref and closed is null
          """).param("id",id).param("role",role.name()).param("decision",read.decision().decisionRef())
          .param("at",Timestamp.from(read.at())).param("expiry",Timestamp.from(proof.expiresAt()))
          .param("grant",proof.grant()).param("revision",proof.revision()).param("ref",ref)
          .param("s",source).param("t",tenant).update()!=1) throw new SecurityException();
    }
  }

  private Optional<Examined> periodicRead(CurrentRead read,String tenant,String source,String ref,MappingReader role) {
    var recorded=db.sql("""
        select e.grant_ref,e.grant_revision,a.subject_id from ouf_onboarding.row_control_event e
        join ouf_authorization.authorization_decision_audit a on a.decision_id=e.event_id
        where e.tenant_id=:t and e.source_id=:s and e.bundle_ref=:ref and e.allowed
          and e.stream=ouf_onboarding.row_read_stream(e.bundle_ref,:role)
        order by e.sequence desc limit 1
        """).param("t",tenant).param("s",source).param("ref",ref).param("role",role.name())
        .query((r,n)->new ReaderAudit(null,r.getString(3),role,r.getString(1),r.getLong(2)))
        .optional().orElse(null);
    var actor=read.principal();
    var proof=read.proof();
    boolean csv=recorded!=null && recorded.grant().startsWith(CsvExecutionRule.ID+":");
    if (!tenant.equals(actor.tenantId()) || recorded==null && !periodicSource(tenant,source)) throw new SecurityException();
    var pointer=active().orElseThrow(AuthorizationPolicyRegistry::unavailable);
    var bundle=executionPolicy(pointer);
    if (csv) bundle=executionRule.scoped(bundle,tenant);
    else if (PeriodicRowAuthority.role(tenant,bundle,actor.servicePrincipalId())!=role
        || revocation(tenant,source,actor.servicePrincipalId()).isPresent()) throw new SecurityException();
    var resource=periodicResource(csv,tenant,source);
    var now=Instant.now();
    var result=AuthorizationPolicy.evaluateWithGrants(bundle,actor,resource,CsvExecutionRule.READ,"READ",now);
    var decision=result.decision();
    if (!decision.allowed()) {
      if (csv) throw new SecurityException();
      deny(audit(actor,CsvExecutionRule.READ,"READ",now,decision),ref,actor.servicePrincipalId(),source,role);
      return Optional.empty();
    }
    if(proof!=null && proof.expiresAt()!=null) proof=proof.bounded(now,result.nextChange());
    if (proof==null || MappingReader.ofGrant(csv?executionRule.prefix(tenant):PeriodicRowAuthority.namespace(tenant),proof.grant())!=role
        || recorded!=null && recorded.grant().equals(proof.grant()) && proof.revision()<recorded.revision()
        || proof.expiresAt()==null || !proof.expiresAt().isAfter(now)
        || !proves(bundle,proof,actor,resource,CsvExecutionRule.READ,"READ",now)) throw new SecurityException();
    var checked=new Examined(actor,now,decision,Optional.of(proof));
    if(!csv) confirmRole(tenant,source,ref,role,pointer,checked);
    return Optional.of(checked);
  }

  // A grant refers to the original decision even while its renewal is in flight.
  // The caller has verified the current proof and holds the policy and source locks.
  private void confirmRole(String tenant,String source,String ref,MappingReader role,ActiveBundle pointer,Examined checked) {
    var pending=db.sql("""
        select event_id from ouf_onboarding.row_pending_read_confirmation
        where tenant_id=:t and source_id=:s and bundle_ref=:ref and reader_role=:role and fresh_until<=:until
        """).param("t",tenant).param("s",source).param("ref",ref).param("role",role.name())
        .param("until",Timestamp.from(checked.proof().orElseThrow().expiresAt())).query(UUID.class).list();
    for(var event:pending) isolatedConfirmation(()->confirm(event,pointer,checked));
  }

  private static ResourceContext periodicResource(boolean csv,String tenant,String source) {
    return csv?CsvExecutionRule.resource(tenant,source,CsvExecutionRule.READ):
        new ResourceContext("published-configuration",source,tenant,null,Map.of("module","ONBOARDING","sourceRef",source));
  }

  // Caller holds the active-policy and source locks. Return a refusal so a genuine DENY and
  // its V62 fanout commit before the caller rejects the request. Drift alone is not a DENY.
  public boolean refused(CurrentRead read,ReaderAudit audit,String tenant,String source,String ref,
                         Instant until,PolicyBundle bundle) {
    var actor=read.principal();
    boolean csv=audit.grant().startsWith(CsvExecutionRule.ID+":");
    if (!tenant.equals(actor.tenantId()) || read.proof()==null
        || !csv && (PeriodicRowAuthority.role(tenant,bundle,actor.servicePrincipalId())!=audit.role()
            || revocation(tenant,source,actor.servicePrincipalId()).isPresent())) return true;
    if(csv) bundle=executionRule.scoped(bundle,tenant);
    var resource=periodicResource(csv,tenant,source);
    var capability="ouf.onboarding.configuration.read";
    var now=Instant.now();
    var decision=AuthorizationPolicy.evaluate(bundle,actor,resource,capability,"READ",now);
    if (!decision.allowed()) {
      UUID id=audit(actor,capability,"READ",now,decision);
      if (!csv)
        deny(id,ref,actor.servicePrincipalId(),source,audit.role());
      return true;
    }
    var proof=read.proof();
    // A CSV decision confirmed under a later policy keeps its original revision.
    return csv && (MappingReader.ofGrant(executionRule.prefix(tenant),proof.grant())!=audit.role()
            || revocation(tenant,source,actor.servicePrincipalId()).isPresent())
        || !csv && (MappingReader.ofGrant(PeriodicRowAuthority.namespace(tenant),proof.grant())!=audit.role()
            || audit.grant().equals(proof.grant()) && (proof.revision()<audit.revision()
              || proof.revision()==audit.revision() && !audit.subject().equals(actor.subjectId())
              || proof.revision()>audit.revision() && proof.revision()!=bundle.version()))
        || proof.expiresAt()==null || proof.expiresAt().isBefore(until) || !until.isAfter(now)
        || bundle.grants().stream().noneMatch(g->proof.grant().equals(g.grantId())
            && actor.servicePrincipalId().equals(g.servicePrincipalId()))
        || !proves(bundle,proof,actor,resource,capability,"READ",now);
  }

  @Transactional
  public void revokeMapping(PrincipalContext sender,RowAuthority.Revocation e) {
    revokeMapping(sender,e,false);
  }

  @Transactional
  public void revokeMapping(PrincipalContext sender,RowAuthority.Revocation e,boolean csv) {
    RowAuthority authority=csv?csvOwner:rowOwner;
    if (authority==null || !csv && authority instanceof CsvRowAuthority || sender.actorType()!=PrincipalContext.ActorType.SERVICE
        || !sender.tenantId().equals(e.tenant()) || e.eventId()==null || e.grant().isBlank()
        || e.sourceId().isBlank() || e.principal().isBlank() || e.revision()<1
        || e.effectiveAt()==null) throw new SecurityException();
    lockReader(e.sourceId());
    if(!authority.revoked(sender,e)) throw new SecurityException();
    // Keep the original instant for replay identity. The denial is effective immediately.
    Instant deniedAt=revocationTime().decisionAt(e.effectiveAt());
    boolean closes=!(authority instanceof PolicyRowAuthority policyOwner) || policyOwner.closes(e);
    // The verified grant carries its role even after the slot has been reassigned.
    var role=authority instanceof PolicyRowAuthority policy
        ?MappingReader.ofGrant(policy.prefix(e.tenant()),e.grant()):revokedRole(e);
    int added=db.sql("""
        insert into ouf_authorization.row_iam_revocation
          (event_id,grant_ref,tenant_id,source_id,principal,revision,effective_at,owner_id,closes,reader_role)
        values(:id,:g,:t,:s,:p,:v,:at,:owner,:closes,:role) on conflict do nothing
        """).param("id",e.eventId()).param("g",e.grant()).param("t",e.tenant()).param("s",e.sourceId())
        .param("p",e.principal()).param("v",e.revision()).param("at",Timestamp.from(e.effectiveAt()))
        .param("owner",sender.servicePrincipalId()).param("closes",closes).param("role",role.name()).update();
    if (added==0) {
      if (!db.sql("""
          select exists(select from ouf_authorization.row_iam_revocation where event_id=:id and grant_ref=:g
            and tenant_id=:t and source_id=:s and principal=:p and revision=:v and effective_at=:at and owner_id=:owner)
          """).param("id",e.eventId()).param("g",e.grant()).param("t",e.tenant()).param("s",e.sourceId())
          .param("p",e.principal()).param("v",e.revision()).param("at",Timestamp.from(e.effectiveAt()))
          .param("owner",sender.servicePrincipalId()).query(Boolean.class).single()) throw new SecurityException();
      return;
    }
    // A client already replaced is only kept out. A denial for the consumers would end the source of the others.
    if (!closes) return;
    var streams=db.sql("""
        select distinct c.bundle_ref from ouf_onboarding.row_control_event c
        where c.operation='MAPPING_READ' and c.tenant_id=:t and c.source_id=:s
          and c.stream=ouf_onboarding.row_read_stream(c.bundle_ref,:role)
        order by c.bundle_ref
        """).param("t",e.tenant()).param("s",e.sourceId()).param("role",role.name()).query(String.class).list();
    for (String ref:streams) {
      UUID id=UUID.randomUUID();
      db.sql("""
          insert into ouf_authorization.authorization_decision_audit(decision_id,decision_ref,bundle_id,
            bundle_version,tenant_id,subject_id,service_principal_id,capability_id,operation,allowed,
            decision_code,authentication_context_ref,decided_at)
          select :id,:ref,bundle_id,version,:t,:p,:p,'ouf.onboarding.configuration.read','READ',false,
            'IAM_REVOKED',:auth,:at from ouf_authorization.active_policy_bundle where singleton_key
          """).param("id",id).param("ref","iam:"+e.eventId()).param("t",e.tenant()).param("p",e.principal())
          .param("auth",sender.authenticationContextRef()).param("at",Timestamp.from(deniedAt)).update();
      deny(id,ref,e.principal(),e.sourceId(),role);
    }
  }

  private MappingReader revokedRole(RowAuthority.Revocation event) {
    var roles=db.sql("""
        select distinct ouf_onboarding.row_read_role(e.bundle_ref,e.stream)
        from ouf_onboarding.row_control_event e
        join ouf_authorization.authorization_decision_audit a on a.decision_id=e.event_id
        where e.tenant_id=:t and e.source_id=:s and e.operation='MAPPING_READ'
          and e.grant_ref=:grant and a.service_principal_id=:client
        """).param("t",event.tenant()).param("s",event.sourceId()).param("grant",event.grant())
        .param("client",event.principal()).query(String.class).list();
    if(roles.isEmpty() && periodicSource(event.tenant(),event.sourceId()))
      return MappingReader.ofGrant(PeriodicRowAuthority.namespace(event.tenant()),event.grant());
    if(roles.isEmpty()) return configured(event.principal());
    if(roles.size()!=1) throw new SecurityException();
    return MappingReader.valueOf(roles.getFirst());
  }

  private void deny(UUID audit,String ref,String reader,String source,MappingReader role) {
    db.sql("select ouf_onboarding.row_read_decision(:id,:ref,:reader,:source,:role)").param("role",role.name())
        .param("id",audit).param("reader",reader).param("ref",ref).param("source",source).query().singleRow();
  }

  private record IamRevocation(UUID event,boolean closes) {
    AuthorizationDecision decision(ActiveBundle policy) {
      return new AuthorizationDecision(false,"IAM_REVOKED","iam:"+event,policy.bundleId(),policy.version());
    }
  }

  private Optional<IamRevocation> revocation(String tenant,String source,String client) {
    return db.sql("""
        select event_id,closes from ouf_authorization.row_iam_revocation where tenant_id=:t and source_id=:s
          and principal=:p order by closes desc,revision desc,event_id limit 1
        """).param("t",tenant).param("s",source).param("p",client)
        .query((r,i)->new IamRevocation(r.getObject(1,UUID.class),r.getBoolean(2))).optional();
  }

  private AuthorizationDecision evaluate(PrincipalContext principal, ResourceContext resource,
      String capabilityId, String operation, Instant now, String ref) {
    return evaluate(principal,resource,capabilityId,operation,now,ref,false,false);
  }

  private AuthorizationDecision evaluate(PrincipalContext principal, ResourceContext resource,
      String capabilityId, String operation, Instant now, String ref,boolean csv,boolean execution) {
    return check(principal,resource,capabilityId,operation,now,ref,csv,execution).decision();
  }

  private record Checked(AuthorizationDecision decision,Instant nextChange) {
    Optional<Instant> requireAllowed() {
      if(!decision.allowed()) throw new SecurityException();
      return Instant.MAX.equals(nextChange)?Optional.empty():Optional.of(nextChange);
    }
  }

  private Checked check(PrincipalContext principal,ResourceContext resource,String capabilityId,String operation,
                        Instant now,String ref,boolean csv,boolean execution) {
    ActiveBundle pointer = active().orElseThrow(() -> new IllegalStateException("no active policy bundle"));
    PolicyBundle bundle = execution || ref!=null?executionPolicy(pointer):load(pointer.bundleId(), pointer.version());
    boolean adoption="ouf.semantic.discovery.adopt".equals(capabilityId);
    if(adoption) {
      if(!"semantic.proposalcommand".equals(resource.resourceType()) || resource.resourceId()==null
          || resource.resourceId().isBlank()) throw new SecurityException();
      bundle=adoptionPolicy(bundle,resource.resourceId());
    }
    if(execution) bundle=executionRule.scoped(bundle,principal.tenantId());
    if (csv) bundle=csvRule.scoped(bundle,principal.tenantId());
    var result=AuthorizationPolicy.evaluateWithGrants(bundle,principal,resource,capabilityId,operation,now);
    var decision=result.decision();
    if(adoption) {
      decision=new AuthorizationDecision(decision.allowed(),decision.decisionCode(),
          decision.decisionRef()+":"+resource.resourceId(),decision.bundleId(),decision.bundleVersion(),
          decision.permittedDetailLevel(),decision.resourceScope());
    }
    String source=resource.attributes().get("sourceRef");
    boolean periodic=ref!=null && !execution && periodicSource(principal.tenantId(),source);
    var periodicRole=periodic?PeriodicRowAuthority.role(principal.tenantId(),bundle,principal.servicePrincipalId()):null;
    RowAuthority.ReadProof proof=null;
    Optional<IamRevocation> revoked=Optional.empty();
    if(execution && ref==null && revocation(principal.tenantId(),source,principal.servicePrincipalId()).isPresent())
      throw new SecurityException();
    if (periodic && decision.allowed()) {
      // Only a new CHECK pair can reopen the initial read after the original proofs have expired.
      var state=db.sql("""
          select state in ('WITHDRAWING','WITHDRAWN') ended,least((archive::jsonb#>>'{attestations,0,expiresAt}')::timestamptz,
            (archive::jsonb#>>'{attestations,1,expiresAt}')::timestamptz)<=clock_timestamp()
            and not exists(select from ouf_onboarding.row_control_event where bundle_ref=:r
              and stream=ouf_onboarding.row_read_stream(:r,:role)) awaiting
          from ouf_onboarding.row_periodic_lifecycle where bundle_ref=:r
          """).param("r",ref).param("role",periodicRole.name()).query().singleRow();
      if (Boolean.TRUE.equals(state.get("ended"))) throw new SecurityException();
      if (Boolean.TRUE.equals(state.get("awaiting"))) throw unavailable();
    }
    if (ref!=null) {
      revoked=revocation(principal.tenantId(),source,principal.servicePrincipalId());
      if (revoked.isPresent()) decision=revoked.get().decision(pointer);
      else if (decision.allowed()) {
        if (periodic && (rowOwner==null || rowOwner instanceof CsvRowAuthority)) throw unavailable();
        proof=execution?csvOwner.read(principal,source,ref):rowOwner==null?null:rowOwner.read(principal,source,ref);
        if(proof!=null && proof.expiresAt()!=null) proof=proof.bounded(now,result.nextChange());
        if (proof==null || proof.grant().isBlank() || proof.revision()<1 || !proof.expiresAt().isAfter(now)
            || !proves(bundle,proof,principal,resource,capabilityId,operation,now)) {
          if (periodic) throw unavailable();
          decision=new AuthorizationDecision(false,"UNPROVEN_GRANT",decision.decisionRef(),pointer.bundleId(),pointer.version());
        }
      }
    }
    UUID auditId=audit(principal,capabilityId,operation,now,decision);
    if (ref!=null) {
      if (!decision.allowed()) {
        // A permission missing from the policy may come back: the CSV reading is refused and audited, and the
        // run waits. Only the revocation of a reader in force is recorded for the consumers and closes it.
        // revokeMapping already sent any CSV refusal under the source lock.
        if (!execution && revoked.isEmpty()) {
          var role=periodic?periodicRole:configured(principal.servicePrincipalId());
          deny(auditId,ref,principal.servicePrincipalId(),source,role);
        }
      }
      else {
        // A new event would replace the decision already bound to the run.
        var role=execution?MappingReader.ofGrant(executionRule.prefix(principal.tenantId()),proof.grant())
            :periodic?periodicRole:configured(principal.servicePrincipalId());
        confirmRole(principal.tenantId(),source,ref,role,pointer,new Examined(principal,now,decision,Optional.of(proof)));
        db.sql("""
            insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,
              operation,stream,sequence,version_id,authority_version,decision_ref,allowed,effective_at,
              fresh_until,grant_ref,grant_revision)
            select :id,b.tenant_id,b.source_id,b.bundle_ref,'AUTHORIZATION','MAPPING_READ',
              ouf_onboarding.row_read_stream(b.bundle_ref,:role),
              coalesce(prev.sequence,0)+1,p.onboarding_version_id,coalesce(prev.authority_version,0)+1,
              :decision,true,:at,:expiry,:grant,:revision
            from ouf_onboarding.row_mapping_bundle b join ouf_onboarding.published_configuration p using(publication_id)
            left join lateral (select * from ouf_onboarding.row_control_event c where c.bundle_ref=b.bundle_ref
                and c.stream=ouf_onboarding.row_read_stream(b.bundle_ref,:role)
                order by c.sequence desc limit 1) prev on true
            where b.bundle_ref=:ref and b.source_id=:s and b.tenant_id=:t
              and (prev.event_id is null or not :periodic and prev.allowed and not prev.renewal
                and (prev.grant_ref<>:grant or prev.grant_revision<:revision or (:csv and prev.grant_revision=:revision
                  and prev.fresh_until<=clock_timestamp() and exists(select from ouf_onboarding.csv_execution x
                    where x.publication_id=b.publication_id and x.reissue='READERS' and x.incident is null)))
                and not ((:csv or prev.grant_ref<>:grant)
                  and exists(select from ouf_onboarding.row_live_decision l where l.event_id=prev.event_id)))
            """).param("id",auditId).param("role",role.name()).param("decision",decision.decisionRef())
            .param("at",Timestamp.from(now)).param("expiry",Timestamp.from(proof.expiresAt()))
            .param("grant",proof.grant()).param("revision",proof.revision()).param("ref",ref).param("s",source)
            .param("periodic",periodic).param("csv",execution).param("t",principal.tenantId()).update();
        if (!db.sql("""
            select exists(select from ouf_onboarding.row_live_decision where bundle_ref=:ref and tenant_id=:t
              and source_id=:s and stream=ouf_onboarding.row_read_stream(:ref,:role)
              and (:reconfirmed or grant_ref<>:g or grant_revision=:v) and fresh_until<=:expiry)
            """).param("ref",ref).param("t",principal.tenantId()).param("s",source).param("role",role.name())
            .param("reconfirmed",execution || periodic).param("g",proof.grant()).param("v",proof.revision()).param("expiry",Timestamp.from(proof.expiresAt()))
            .query(Boolean.class).single()) {
          if (periodic) throw unavailable();
          throw new SecurityException();
        }
      }
    }
    return new Checked(decision,result.nextChange());
  }

  private UUID audit(PrincipalContext principal,String capabilityId,String operation,Instant now,AuthorizationDecision decision) {
    UUID auditId = UUID.randomUUID();
    db.sql("""
        insert into ouf_authorization.authorization_decision_audit(
          decision_id,decision_ref,bundle_id,bundle_version,tenant_id,subject_id,service_principal_id,
          capability_id,operation,allowed,decision_code,authentication_context_ref,decided_at)
        values(:decisionId,:decisionRef,:bundleId,:bundleVersion,:tenantId,:subjectId,:servicePrincipalId,
          :capabilityId,:operation,:allowed,:decisionCode,:authenticationContextRef,:decidedAt)
        """)
        .param("decisionId", auditId)
        .param("decisionRef", decision.decisionRef())
        .param("bundleId", decision.bundleId())
        .param("bundleVersion", decision.bundleVersion())
        .param("tenantId", principal.tenantId())
        .param("subjectId", principal.subjectId())
        .param("servicePrincipalId", principal.servicePrincipalId())
        .param("capabilityId", capabilityId)
        .param("operation", operation)
        .param("allowed", decision.allowed())
        .param("decisionCode", decision.decisionCode())
        .param("authenticationContextRef", principal.authenticationContextRef())
        .param("decidedAt", Timestamp.from(now))
        .update();
    return auditId;
  }

  private static boolean proves(PolicyBundle bundle,RowAuthority.ReadProof proof,PrincipalContext actor,
      ResourceContext resource,String capability,String operation,Instant now) {
    var matches=bundle.grants().stream().filter(g->g.grantId().equals(proof.grant())).toList();
    if (matches.size()!=1 || proof.expiresAt().isAfter(matches.getFirst().validUntil())) return false;
    var grant=matches.getFirst();
    var constraints=grant.constraints();
    if (constraints!=null && constraints.maxAuthenticationAgeSeconds()!=null
        && (actor.claims()==null || actor.claims().authenticatedAt()==null || proof.expiresAt().isAfter(
            actor.claims().authenticatedAt().plusSeconds(constraints.maxAuthenticationAgeSeconds())))) return false;
    return AuthorizationPolicy.evaluate(new PolicyBundle(bundle.bundleId(),bundle.version(),bundle.publishedAt(),
        bundle.capabilities(),matches),actor,resource,capability,operation,now).allowed();
  }

  public long decisionAuditCount(String tenantId) {
    return db.sql("select count(*) from ouf_authorization.authorization_decision_audit where tenant_id=:tenant")
        .param("tenant", tenantId).query(Long.class).single();
  }

  public String transportHash(PolicyBundle bundle){try{return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(json.writer().without(com.fasterxml.jackson.databind.SerializationFeature.INDENT_OUTPUT).writeValueAsBytes(bundle)));}catch(Exception e){throw new IllegalStateException(e);}}

  public Map<String, Object> activeMetadata() {
    return active().<Map<String, Object>>map(a -> Map.of(
        "bundleId", a.bundleId(),
        "version", a.version(),
        "activatedAt", a.activatedAt())).orElseGet(Map::of);
  }

  public record PublishedBundle(String bundleId, long version, String contentHash, boolean inserted) {}
  public record ActiveBundle(String bundleId, long version, Instant activatedAt) {}

  private static String require(String value, String name) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is required");
    return value;
  }
}
