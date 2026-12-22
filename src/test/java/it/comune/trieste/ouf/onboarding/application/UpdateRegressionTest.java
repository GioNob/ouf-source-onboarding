package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static it.comune.trieste.ouf.onboarding.application.UpdateReleaseService.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.domain.*;
import it.comune.trieste.ouf.onboarding.authorization.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import static it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN;
import static it.comune.trieste.ouf.onboarding.application.UpdateAccess.CONFIRM;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class UpdateRegressionTest {
  private final ObjectMapper json=new ObjectMapper().findAndRegisterModules();

  @Test void onlyEffectiveRoleGrantsBindConfirmation() {
    var registry=mock(AuthorizationPolicyRegistry.class);
    var now=Instant.parse("2026-01-01T00:00:00Z");
    var access=new UpdateAccess(registry,mock(SuperadminAuthority.class),"issuer","tenant","site",
        "reader","admin","producer","consumer",true,true,Optional.of(Clock.fixed(now,ZoneOffset.UTC)),
        new CanonicalHash(json));
    var actor=new PrincipalContext("user","tenant",HUMAN,null,"acr","issuer","site",Set.of(CONFIRM),
        new PrincipalContext.IdentityClaims(Set.of("admin"),"acr",Set.of(),null));
    var capabilities=List.of(new CapabilityDescriptor(CONFIRM,"EXECUTE",CONFIRM,Set.of(HUMAN)));
    var constraints=new GrantConstraints("ALLOW","admin",null,null,null,null,null,null,null,null);
    var original=new Grant("one",CONFIRM,"tenant",null,null,null,Instant.EPOCH,now.plusSeconds(60),constraints);
    var unrelated=new Grant("two",CONFIRM,"tenant","someoneElse",null,null,Instant.EPOCH,now.plusSeconds(60));
    var modified=new Grant("one",CONFIRM,"tenant",null,null,null,Instant.EPOCH,now.plusSeconds(120),constraints);
    when(registry.active()).thenReturn(Optional.of(new AuthorizationPolicyRegistry.ActiveBundle("site",1,now)),
        Optional.of(new AuthorizationPolicyRegistry.ActiveBundle("site",2,now)),
        Optional.of(new AuthorizationPolicyRegistry.ActiveBundle("site",3,now)));
    when(registry.load("site",1)).thenReturn(new PolicyBundle("site",1,now,capabilities,List.of(original)));
    when(registry.load("site",2)).thenReturn(new PolicyBundle("site",2,now,capabilities,List.of(unrelated,original)));
    when(registry.load("site",3)).thenReturn(new PolicyBundle("site",3,now,capabilities,List.of(unrelated,modified)));
    when(registry.authorizeActive(any(),any(),anyString(),anyString(),any()))
        .thenReturn(new AuthorizationDecision(true,"ALLOW","ref","site",1));
    String grant=access.human(actor,true);
    assertThat(access.human(actor,true)).isEqualTo(grant);
    assertThat(access.human(actor,true)).isNotEqualTo(grant);
  }

  @Test void onlyFailureMayOmitReceiptReference() {
    var input=json.createObjectNode().put("state","RELEASE_FAILED");
    validateReceipt(input);
    input.putNull("receiptRef");
    assertThatThrownBy(()->validateReceipt(input)).isInstanceOf(DomainFailure.class);
    for (String state:List.of("INSTALLED","RECOVERED")) {
      input.put("state",state).remove("receiptRef");
      assertThatThrownBy(()->validateReceipt(input)).isInstanceOf(DomainFailure.class);
      validateReceipt(input.put("receiptRef","a".repeat(64)));
    }
  }

  @Test void completionIsIndependentOfConclusion() {
    var input=json.createObjectNode().put("status","completed");
    assertThat(endedBeforeApply(false,input)).isTrue();
    for (String outcome:List.of("startup_failure","skipped","success","future")) {
      input.put("conclusion",outcome);
      assertThat(endedBeforeApply(false,input)).isTrue();
      assertThat(endedBeforeApply(true,input)).isFalse();
    }
    assertThat(endedBeforeApply(false,input.put("status","in_progress"))).isFalse();
  }

  @Test void scansCannotReplaceReviewOrDecision() {
    for (String state:UpdateProposal.SCAN_STATES) {
      var p=json.createObjectNode().put("state",state);
      var old=new UpdateNoticeService.Notice("n",1,p,state,null,null,null,null);
      for (String target:UpdateProposal.SCAN_STATES)
        assertThat(UpdateNoticeService.scanChange(old,target)).isEqualTo(!target.equals(state));
      for (String locked:List.of("IN_REVIEW","DISPATCH_PENDING","BLOCKED","INSTALLED","REJECTED")) {
        var decided=new UpdateNoticeService.Notice("n",1,p,locked,null,null,UUID.randomUUID(),null);
        assertThat(UpdateNoticeService.scanChange(decided,"DETECTED")).isFalse();
      }
    }
  }
}
