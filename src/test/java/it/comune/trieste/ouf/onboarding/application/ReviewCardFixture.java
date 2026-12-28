package it.comune.trieste.ouf.onboarding.application;

import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.AuthorizationDecision;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.authorization.AuthorizationPolicyRegistry;
import java.util.*;
import org.mockito.stubbing.OngoingStubbing;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.util.ReflectionTestUtils;

/** Exercise the real HUMAN review routing and the historical live catalogue check. */
public final class ReviewCardFixture {
  private static final String WRITE="ouf.onboarding.configuration.write";
  public final PrincipalContext actor=new PrincipalContext("reader","tenant",PrincipalContext.ActorType.HUMAN,
      null,"acr","issuer","audience",Set.of(WRITE));
  public final UUID csvId=UUID.randomUUID(), historicalId=UUID.randomUUID();
  public final ManagedOnboardingReviewService review;
  private final UUID practice=UUID.randomUUID();
  private final RowCsvPractice csv=mock(RowCsvPractice.class);
  private final RowSemantic semantic=mock(RowSemantic.class);

  @SuppressWarnings("unchecked")
  public ReviewCardFixture() {
    var db=mock(JdbcClient.class,RETURNS_DEEP_STUBS);
    var onboarding=mock(OnboardingService.class);
    var policy=mock(AuthorizationPolicyRegistry.class);
    when(policy.authorizeActive(eq(actor),any(),eq(WRITE),eq("COMMAND"),any()))
        .thenReturn(new AuthorizationDecision(true,"ALLOW","test","test",1));
    review=new ManagedOnboardingReviewService(db,onboarding,null,null,policy,null,null,null,"");
    ReflectionTestUtils.setField(review,"csv",csv);
    when(csv.challenge("tenant",csvId)).thenReturn(Optional.of(practice));
    when(csv.challenge("tenant",historicalId)).thenReturn(Optional.empty());
    when(db.sql(contains("csv_practice")).param("p",practice).query(String.class).single()).thenReturn("csv");

    var version=UUID.randomUUID();
    when(db.sql(contains("managed_onboarding_review")).param("c",historicalId).param("t","tenant").query().listOfRows())
        .thenReturn(List.of(Map.of("source_id","historical","onboarding_version_id",version)));
    when(onboarding.version("historical",version))
        .thenReturn(Map.of("state","IN_REVIEW","configuration",Map.of("rowModel",Map.of())));
    ObjectProvider<RowPublication> publications=mock(ObjectProvider.class);
    when(publications.getIfAvailable()).thenReturn(new RowPublication(db,null,null,null,semantic,null,null));
    ReflectionTestUtils.setField(review,"publications",publications);
  }

  public OngoingStubbing<Map<String,Object>> csvCard() {
    return when(csv.card(actor,csvId,practice));
  }

  public void failBoth(RuntimeException failure) {
    csvCard().thenThrow(failure);
    when(semantic.catalog("tenant")).thenThrow(failure);
  }
}
