package it.comune.trieste.ouf.onboarding.authorization;

import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.*;
import static it.comune.trieste.ouf.onboarding.authorization.AnalysisMandate.Error.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.onboarding.application.ManagedFileService;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import org.springframework.test.util.ReflectionTestUtils;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.authorization.PrincipalContext.ActorType;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class LocalMandatePolicyTest {
  @Test void missingHistoricalFileIsDeniedLocally() {
    var settings = mock(AnalysisMandateSettings.class);
    when(settings.isLocal()).thenReturn(true);
    var files = mock(ManagedFileService.class, invocation -> {
      throw new DomainFailure(org.springframework.http.HttpStatus.NOT_FOUND,"ONB_FILE_PROFILE_NOT_FOUND","missing");
    });
    var registry = new AnalysisMandateRegistry(null,mock(org.springframework.transaction.PlatformTransactionManager.class),
        settings,null,null,HASH,null,files,false);
    var file = new Binding("id",java.util.UUID.randomUUID().toString(),java.util.UUID.randomUUID().toString(),
        "c".repeat(64),"issuer","city","alice","plan","mcp","start","command",binding.policyEpoch(),SCOPES,null,null,null,null);
    assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(registry,"verifyUnitProfile",file))
        .isInstanceOf(Failure.class).hasMessage("CURRENT_RIGHTS_DENIED");
  }

  @Test void releaseRegistersBothTableOperationsForHumans() {
    var revisions = mock(CapabilityRevisionRegistry.class);
    new ReleaseCapabilityRegistration(revisions,new ObjectMapper()).run(null);
    for (String op : List.of("row-classes","assess")) {
      verify(revisions).register(eq("semantic"),argThat(c -> c.capabilityId().equals("ouf.semantic.discovery."+op)
          && c.operation().equals(op.equals("assess") ? "COMMAND" : "READ")
          && c.requiredScope().equals("ouf.semantic.discovery")
          && c.allowedActors().equals(Set.of(ActorType.HUMAN))),anyString());
    }
  }

  static final List<String> SCOPES = List.of("ouf.semantic.discovery", "ouf.semantic.search");
  static final CanonicalHash HASH = new CanonicalHash(new ObjectMapper().findAndRegisterModules());
  static final long NOW = 1800000000000L;
  static final Consent MFA = new Consent("mfa", List.of("otp", "pwd"), NOW - 1000);

  private static List<CapabilityDescriptor> releasedCapabilities() {
    var capabilities = new ArrayList<CapabilityDescriptor>();
    var revisions = mock(CapabilityRevisionRegistry.class);
    doAnswer(call -> capabilities.add(call.getArgument(1)))
        .when(revisions).register(eq("semantic"),any(),anyString());
    new ReleaseCapabilityRegistration(revisions,new ObjectMapper()).run(null);
    return List.copyOf(capabilities);
  }

  static PolicyBundle bundle(String id, long version, Instant now) {
    var capabilities = releasedCapabilities();
    var grants = new ArrayList<Grant>();
    for (String op : TABLE_OPERATIONS) {
      String cap = op.endsWith(".request") ? "ouf.semantic.discovery" : "ouf." + op;
      grants.add(new Grant(op, cap, "city", "alice", null, null, now.minusSeconds(30), now.plusSeconds(600)));
    }
    return new PolicyBundle(id, version, now, capabilities, grants);
  }

  private final PolicyBundle policy = bundle("policy", 7, Instant.ofEpochMilli(NOW));
  private final List<Grant> grants = new ArrayList<>(policy.grants());
  private final Binding binding = new Binding("id","asset","profile","schema","issuer","city","alice",
      "plan","mcp","start","command", HASH.of(List.of("policy",7)).substring(7), SCOPES,null,null,null,1);

  private AnalysisMandateRights.Snapshot evaluate(Consent consent, long now, List<String> roles) {
    var current = new PolicyBundle("policy", 7, policy.publishedAt(), policy.capabilities(), grants);
    return LocalMandatePolicy.evaluate(current, binding, consent, roles, "aud", now, HASH);
  }

  @Test void allSixGrantsAreMandatoryAndOrdinaryMandatesOnlyNeedFour() {
    var ordinary = new Binding("id","asset","profile","schema","issuer","city","alice",
        "plan","mcp","start","command", binding.policyEpoch(), SCOPES,null,null,null,null);
    for (int i=0; i<6; i++) {
      var removed = grants.remove(i);
      assertThatThrownBy(() -> evaluate(MFA, NOW, List.of())).hasMessage("CURRENT_RIGHTS_DENIED");
      if (i>=4) LocalMandatePolicy.evaluate(new PolicyBundle("policy",7,policy.publishedAt(),policy.capabilities(),
          grants),ordinary,MFA,List.of(),"aud",NOW,HASH);
      grants.add(i, removed);
    }
    assertThat(LocalMandatePolicy.epoch("p<&>",7,HASH))
        .isEqualTo(HASH.ofBytes("[\"p\\u003c\\u0026\\u003e\",7]".getBytes(java.nio.charset.StandardCharsets.UTF_8)).substring(7));
  }

  @Test void anotherAllowCannotHideRoleLossOrAnExpiredGrantWithinOneVersion() {
    var g = grants.getFirst();
    grants.add(new Grant("extra",g.capabilityId(),"city","alice",null,null,g.validFrom(),
        Instant.ofEpochMilli(NOW+500)));
    var before = evaluate(MFA,NOW,List.of("staff","reader"));
    java.util.Collections.reverse(grants);
    assertThat(evaluate(MFA,NOW,List.of("reader","staff")).rightsHash()).isEqualTo(before.rightsHash());
    assertThat(evaluate(MFA,NOW,List.of("reader")).rightsHash()).isNotEqualTo(before.rightsHash());
    assertThat(evaluate(MFA,NOW+500,List.of("staff","reader")).rightsHash()).isNotEqualTo(before.rightsHash());
    assertThat(before.validUntilMs()).isEqualTo(NOW+500);
  }

  @Test void unrelatedGrantsNeverShortenTheReceiptButAnApplicableFutureDenyDoes() {
    var before = evaluate(MFA,NOW,List.of());
    var g = grants.getFirst();
    var now = Instant.ofEpochMilli(NOW);
    grants.add(new Grant("bob",g.capabilityId(),"city","bob",null,null,g.validFrom(),now.plusMillis(200)));
    assertThat(evaluate(MFA,NOW,List.of()).validUntilMs()).isEqualTo(NOW+30000);
    grants.add(new Grant("other",g.capabilityId(),"city","alice",null,null,now.plusMillis(100),g.validUntil(),
        new GrantConstraints("DENY",null,"capability","other",null,null,null,null,null,null)));
    grants.add(new Grant("staff",g.capabilityId(),"city",null,null,null,g.validFrom(),now.plusMillis(50),
        new GrantConstraints("ALLOW","staff",null,null,null,null,null,null,null,null)));
    var after = evaluate(MFA,NOW,List.of());
    assertThat(after.rightsHash()).isEqualTo(before.rightsHash());
    assertThat(after.validUntilMs()).isEqualTo(before.validUntilMs());
    grants.add(new Grant("stop",g.capabilityId(),"city","alice",null,null,now.plusMillis(900),g.validUntil(),
        new GrantConstraints("DENY",null,"capability","id",null,null,null,null,null,null)));
    assertThat(evaluate(MFA,NOW,List.of()).validUntilMs()).isEqualTo(NOW+900);
    assertThatThrownBy(() -> evaluate(MFA,NOW+900,List.of())).hasMessage("CURRENT_RIGHTS_DENIED");
  }

  @Test void grantAndAuthenticationWindowsMustOverlapToAffectAReceipt() {
    var g = grants.getFirst();
    var now = Instant.ofEpochMilli(NOW);
    var fresh = new GrantConstraints("DENY",null,null,null,null,null,null,"mfa",Set.of("otp"),2L);
    grants.add(new Grant("never",g.capabilityId(),"city","alice",null,null,now.plusSeconds(1),g.validUntil(),fresh));
    assertThat(evaluate(MFA,NOW,List.of()).validUntilMs()).isEqualTo(NOW+30000);
    grants.add(new Grant("overlap",g.capabilityId(),"city","alice",null,null,now.plusMillis(999),g.validUntil(),fresh));
    assertThat(evaluate(MFA,NOW,List.of()).validUntilMs()).isEqualTo(NOW+999);
    assertThatThrownBy(() -> evaluate(MFA,NOW+999,List.of())).hasMessage("CURRENT_RIGHTS_DENIED");
    assertThat(evaluate(MFA,NOW+1000,List.of()).validUntilMs()).isEqualTo(NOW+31000);
  }

  @Test void gatewayAheadDoesNotExtendHalfSecondProofAcrossLockWait() {
    var tick = new java.util.concurrent.atomic.AtomicLong();
    var sample = new MandateClock(() -> NOW + tick.get()/1_000_000,tick::get, now -> true,2000,10000).start();
    sample.verify(NOW);
    sample.gateway(NOW+1500);
    var proof = new Proof("HUMAN","BATCH_V1","FIRST_ROUND",NOW-5000,NOW+1500,NOW+2000,"mfa",List.of());
    tick.set(499_000_000);
    assertThat(sample.verify(NOW+499)).isEqualTo(proof.validUntilMs()-1);
    var settings = mock(AnalysisMandateSettings.class);
    when(settings.clockSkewMs()).thenReturn(2000L);
    var registry = new AnalysisMandateRegistry(null,mock(org.springframework.transaction.PlatformTransactionManager.class),
        settings,null,null,HASH,null,null,false);
    for (long elapsed : List.of(500L,1000L)) {
      tick.set(elapsed*1_000_000);
      long verified = sample.verify(NOW+elapsed);
      assertThat(verified).isEqualTo(proof.observedAtMs()+elapsed);
      assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(registry,"validateProof",proof,verified,System.nanoTime()))
          .isInstanceOf(Failure.class).hasMessage("HUMAN_PROOF_INVALID");
    }
  }

  @Test void springParticipatingLockPreservesDenialsAndRollsBackDatabaseErrors() throws Exception {
    var type = AuthorizationPolicyRegistry.class;
    var source = new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource();
    var tx = source.getTransactionAttribute(type.getMethod("lockMandatePolicy"),type);
    assertThat(tx.rollbackOn(new org.springframework.dao.DataAccessResourceFailureException("db"))).isTrue();
    for (var error : List.of(CURRENT_RIGHTS_UNAVAILABLE,POLICY_CHANGED)) {
      assertThat(tx.rollbackOn(new Failure(error))).isFalse();
    }
  }

  @Test void noServiceAuthorityAndSameDenyAndAuthenticationConstraintsAsSdk() {
    var g = grants.removeFirst();
    for (String service : List.of("plan","mcp")) {
      grants.add(new Grant("service",g.capabilityId(),"city",null,service,null,g.validFrom(),g.validUntil()));
      assertThatThrownBy(() -> evaluate(MFA,NOW,List.of())).hasMessage("CURRENT_RIGHTS_DENIED");
      grants.removeLast();
    }
    for (String effect : List.of("ALLOW","DENY")) {
      grants.add(new Grant(effect,g.capabilityId(),"city",null,null,null,g.validFrom(),g.validUntil(),
          new GrantConstraints(effect,"staff","capability",null,null,null,null,"mfa",Set.of("otp"),5L)));
    }
    var staff = List.of("staff");
    assertThatThrownBy(() -> evaluate(MFA,NOW,staff)).hasMessage("CURRENT_RIGHTS_DENIED");
    grants.removeLast();
    evaluate(MFA,NOW,staff);
    for (Consent invalid : List.of(new Consent("weak",MFA.amr(),NOW),new Consent("mfa",List.of(),NOW),
        new Consent("mfa",MFA.amr(),NOW-5000))) {
      assertThatThrownBy(() -> evaluate(invalid,NOW,staff)).hasMessage("CURRENT_RIGHTS_DENIED");
    }
    assertThatThrownBy(() -> evaluate(MFA,NOW,List.of())).hasMessage("CURRENT_RIGHTS_DENIED");
    assertThatThrownBy(() -> evaluate(MFA,NOW+600000,staff)).hasMessage("CURRENT_RIGHTS_DENIED");
  }

  @Test void consentAndClockFailClosed() {
    for (var amr : List.of(List.of("pwd","otp"),List.of("pwd","pwd"),List.of("x".repeat(65)))) {
      assertThatThrownBy(() -> new Consent("mfa",amr,NOW).validate()).hasMessage("HUMAN_PROOF_INVALID");
    }
    assertThatThrownBy(() -> new Consent(null,List.of(),NOW).validate()).hasMessage("HUMAN_PROOF_INVALID");
    new Consent("mfa",List.of(),NOW).validate();
    var wall = new java.util.concurrent.atomic.AtomicLong(NOW);
    var tick = new java.util.concurrent.atomic.AtomicLong(0);
    var clock = new MandateClock(wall::get,tick::get, now -> true, 2000, 10000);
    var sample = clock.start();
    assertThatThrownBy(() -> sample.verify(NOW+3000)).hasMessage("CLOCK_UNVERIFIED");
    sample.verify(NOW+1000);
    assertThatThrownBy(() -> sample.requireCertainDeadline(NOW+500)).hasMessage("CLOCK_UNVERIFIED");
    sample.requireCertainDeadline(NOW);
    sample.requireCertainDeadline(NOW+2000);
    assertThatThrownBy(() -> sample.gateway(NOW-3000)).hasMessage("CLOCK_UNVERIFIED");
    wall.decrementAndGet();
    assertThatThrownBy(() -> sample.verify(NOW)).hasMessage("CLOCK_UNVERIFIED");
    wall.set(NOW+10000);
    tick.set(10000000000L);
    assertThatThrownBy(() -> sample.verify(wall.get())).hasMessage("RIGHTS_EVIDENCE_INVALID");
    assertThatThrownBy(() -> new MandateClock(wall::get,tick::get, now -> false,2000,10000).start())
        .hasMessage("CLOCK_UNVERIFIED");
  }
}
