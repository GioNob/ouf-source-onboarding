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
    return active().orElseThrow();
  }

  @Transactional
  public ActiveBundle publishAndActivate(PolicyBundle bundle, String publishedBy) {
    publish(bundle, publishedBy);
    return activate(bundle.bundleId(), bundle.version());
  }

  public Optional<ActiveBundle> active() {
    return db.sql("select bundle_id,version,activated_at from ouf_authorization.active_policy_bundle where singleton_key=true")
        .query((rs, rowNum) -> new ActiveBundle(rs.getString("bundle_id"), rs.getLong("version"), rs.getTimestamp("activated_at").toInstant()))
        .optional();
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
    var decision=evaluate(actor,resource,capability,capability.endsWith(".read")?"READ":"COMMAND",Instant.now(),null,true);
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
        .query(String.class).single();
    db.sql("select source_id from ouf_onboarding.source where source_id=:s for update")
        .param("s",source).query(String.class).single();
  }

  @Transactional
  public void revokeMapping(PrincipalContext sender,RowAuthority.Revocation e) {
    if (rowOwner==null || sender.actorType()!=PrincipalContext.ActorType.SERVICE
        || !sender.tenantId().equals(e.tenant()) || e.eventId()==null || e.grant().isBlank()
        || e.sourceId().isBlank() || e.principal().isBlank() || e.revision()<1
        || e.effectiveAt().isAfter(Instant.now()) || !rowOwner.revoked(sender,e)) throw new SecurityException();
    lockReader(e.sourceId());
    int added=db.sql("""
        insert into ouf_authorization.row_iam_revocation
          (event_id,grant_ref,tenant_id,source_id,principal,revision,effective_at,owner_id)
        values(:id,:g,:t,:s,:p,:v,:at,:owner) on conflict(event_id) do nothing
        """).param("id",e.eventId()).param("g",e.grant()).param("t",e.tenant()).param("s",e.sourceId())
        .param("p",e.principal()).param("v",e.revision()).param("at",Timestamp.from(e.effectiveAt()))
        .param("owner",sender.servicePrincipalId()).update();
    if (added==0) {
      if (!db.sql("""
          select exists(select from ouf_authorization.row_iam_revocation where event_id=:id and grant_ref=:g
            and tenant_id=:t and source_id=:s and principal=:p and revision=:v and effective_at=:at and owner_id=:owner)
          """).param("id",e.eventId()).param("g",e.grant()).param("t",e.tenant()).param("s",e.sourceId())
          .param("p",e.principal()).param("v",e.revision()).param("at",Timestamp.from(e.effectiveAt()))
          .param("owner",sender.servicePrincipalId()).query(Boolean.class).single()) throw new SecurityException();
      return;
    }
    // Work from the recorded service identity, never from a recipient alias or a cached request.
    var streams=db.sql("""
        select distinct c.bundle_ref from ouf_onboarding.row_control_event c
        join ouf_authorization.authorization_decision_audit a on a.decision_id=c.event_id
        where c.operation='MAPPING_READ' and c.tenant_id=:t and c.source_id=:s and a.service_principal_id=:p
        order by c.bundle_ref
        """).param("t",e.tenant()).param("s",e.sourceId()).param("p",e.principal()).query(String.class).list();
    for (String ref:streams) {
      UUID id=UUID.randomUUID();
      db.sql("""
          insert into ouf_authorization.authorization_decision_audit(decision_id,decision_ref,bundle_id,
            bundle_version,tenant_id,subject_id,service_principal_id,capability_id,operation,allowed,
            decision_code,authentication_context_ref,decided_at)
          select :id,:ref,bundle_id,version,:t,:p,:p,'ouf.onboarding.configuration.read','READ',false,
            'IAM_REVOKED',:auth,:at from ouf_authorization.active_policy_bundle where singleton_key
          """).param("id",id).param("ref","iam:"+e.eventId()).param("t",e.tenant()).param("p",e.principal())
          .param("auth",sender.authenticationContextRef()).param("at",Timestamp.from(e.effectiveAt())).update();
      deny(id,ref,e.principal(),e.sourceId());
    }
  }

  private void deny(UUID audit,String ref,String reader,String source) {
    db.sql("select ouf_onboarding.row_read_decision(:id,:ref,:reader,:source)")
        .param("id",audit).param("reader",reader).param("ref",ref).param("source",source).query().singleRow();
  }

  private AuthorizationDecision evaluate(PrincipalContext principal, ResourceContext resource,
      String capabilityId, String operation, Instant now, String ref) {
    return evaluate(principal,resource,capabilityId,operation,now,ref,false);
  }

  private AuthorizationDecision evaluate(PrincipalContext principal, ResourceContext resource,
      String capabilityId, String operation, Instant now, String ref,boolean csv) {
    ActiveBundle pointer = active().orElseThrow(() -> new IllegalStateException("no active policy bundle"));
    PolicyBundle bundle = load(pointer.bundleId(), pointer.version());
    if (csv) bundle=csvRule.scoped(bundle,principal.tenantId());
    AuthorizationDecision decision = AuthorizationPolicy.evaluate(bundle, principal, resource, capabilityId, operation, now);
    String source=resource.attributes().get("sourceRef");
    RowAuthority.ReadProof proof=null;
    if (ref!=null) {
      var revoked=db.sql("""
          select event_id from ouf_authorization.row_iam_revocation where tenant_id=:t and source_id=:s
            and principal=:p order by revision desc,event_id limit 1
          """).param("t",principal.tenantId()).param("s",source).param("p",principal.servicePrincipalId())
          .query(UUID.class).optional();
      if (revoked.isPresent()) decision=new AuthorizationDecision(false,"IAM_REVOKED","iam:"+revoked.get(),
          pointer.bundleId(),pointer.version());
      else if (decision.allowed()) {
        proof=rowOwner==null?null:rowOwner.read(principal,source,ref);
        if (proof==null || proof.grant().isBlank() || proof.revision()<1 || !proof.expiresAt().isAfter(now)
            || !proves(bundle,proof,principal,resource,capabilityId,operation,now))
          decision=new AuthorizationDecision(false,"UNPROVEN_GRANT",decision.decisionRef(),pointer.bundleId(),pointer.version());
      }
    }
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
    if (ref!=null) {
      if (!decision.allowed()) deny(auditId,ref,principal.servicePrincipalId(),source);
      else {
        db.sql("""
            insert into ouf_onboarding.row_control_event(event_id,tenant_id,source_id,bundle_ref,producer,
              operation,stream,sequence,version_id,authority_version,decision_ref,allowed,effective_at,
              fresh_until,grant_ref,grant_revision)
            select :id,b.tenant_id,b.source_id,b.bundle_ref,'AUTHORIZATION','MAPPING_READ',
              jsonb_build_array('MAPPING_READ',b.bundle_ref,cast(:reader as text))::text,
              coalesce(prev.sequence,0)+1,p.onboarding_version_id,coalesce(prev.authority_version,0)+1,
              :decision,true,:at,:expiry,:grant,:revision
            from ouf_onboarding.row_mapping_bundle b join ouf_onboarding.published_configuration p using(publication_id)
            left join lateral (select * from ouf_onboarding.row_control_event c where c.bundle_ref=b.bundle_ref
                and c.stream=jsonb_build_array('MAPPING_READ',b.bundle_ref,cast(:reader as text))::text
                order by c.sequence desc limit 1) prev on true
            where b.bundle_ref=:ref and b.source_id=:s and b.tenant_id=:t
              and (prev.event_id is null or prev.allowed and prev.grant_ref=:grant and prev.grant_revision<:revision)
            """).param("id",auditId).param("reader",principal.servicePrincipalId()).param("decision",decision.decisionRef())
            .param("at",Timestamp.from(now)).param("expiry",Timestamp.from(proof.expiresAt()))
            .param("grant",proof.grant()).param("revision",proof.revision()).param("ref",ref).param("s",source)
            .param("t",principal.tenantId()).update();
        if (!db.sql("""
            select exists(select from ouf_onboarding.row_live_decision where bundle_ref=:ref and tenant_id=:t
              and source_id=:s and stream=jsonb_build_array('MAPPING_READ',cast(:ref as text),cast(:r as text))::text
              and grant_ref=:g and grant_revision=:v and fresh_until<=:expiry)
            """).param("ref",ref).param("t",principal.tenantId()).param("s",source).param("r",principal.servicePrincipalId())
            .param("g",proof.grant()).param("v",proof.revision()).param("expiry",Timestamp.from(proof.expiresAt()))
            .query(Boolean.class).single()) throw new SecurityException();
      }
    }
    return decision;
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
