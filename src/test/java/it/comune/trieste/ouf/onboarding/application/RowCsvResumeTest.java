package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** An analysis has ended before its card. The next one on the same file goes on, and only one can. */
class RowCsvResumeTest extends RowCsvPracticeFixture {
  private static ObjectNode again(Practice p) { return p.open.deepCopy().put("commandKey",UUID.randomUUID().toString()); }

  /** The new analysis, with its own mandate. */
  private static void goOn(Practice p,Map<String,Object> opened) {
    ((ObjectNode)p.vector.at("/rounds/0/proposal")).put("batchId",UUID.randomUUID().toString().replace("-","").repeat(2));
    p.scope=new RowModelArchive.Scope((UUID)opened.get("onboardingVersionId"),UUID.randomUUID());
  }

  private static void inUse(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
    assertThatThrownBy(call).isInstanceOfSatisfying(DomainFailure.class,f->
        assertThat(f.code()).isEqualTo("ONB_REVISION_ASSET_SOURCE_CONFLICT"));
  }

  @ParameterizedTest @ValueSource(strings={"DRAFT","VERIFYING","PASS"})
  void theNextAnalysisTakesOverADraftThatNoCardHasShown(String phase) throws Exception {
    var p=new Practice(4);
    if(!"DRAFT".equals(phase)) p.propose();
    if("PASS".equals(phase)) {
      p.pages();
      p.attest();
    }
    var before=p.scope;
    var late=p.proposal();
    var opened=csv.open(p.user,again(p),"again");
    assertThat(opened.get("onboardingVersionId")).isNotEqualTo(before.practiceRef());
    assertThat(opened).containsEntry("sourceId",p.id);
    assertThatThrownBy(()->csv.propose(()->p.user,before,1,late)).isInstanceOf(RuntimeException.class);
    if("VERIFYING".equals(phase)) assertThatThrownBy(p::attest).isInstanceOf(RuntimeException.class);
    inUse(()->csv.open(p.user,p.open,"retry")); // The same command as the first analysis.
    assertThat(csv.read(p.user,p.id,before.practiceRef())).containsEntry("state","HELD")
        .extracting("next").asString().contains("CSV_PRACTICE_RESUMED");
    goOn(p,opened);
    p.propose();
    p.pages();
    p.attest();
    assertThat(p.prepare()).containsEntry("state","IN_REVIEW");
    // Now a person has a card.
    inUse(()->csv.open(p.user,again(p),"after the card"));
    p.approve();
    inUse(()->csv.open(p.user,again(p),"after the decision"));
    p.publish();
  }

  @Test void nobodyElseTakesOverTheDraft() throws Exception {
    var p=new Practice(2);
    var other=new PrincipalContext("another",p.tenant,PrincipalContext.ActorType.HUMAN,"mcp","acr","issuer","audience",p.user.scopes());
    assertThatThrownBy(()->csv.open(other,again(p),"another")).isInstanceOf(RuntimeException.class);
    assertThat(csv.read(p.user,p.id,p.scope.practiceRef())).containsEntry("state","PINNED");
  }

  @Test void ofTwoAnalysesTogetherOnlyOneTakesOver() throws Exception {
    var p=new Practice(3);
    // Both have seen the same draft before either changes it.
    var together=new CyclicBarrier(2);
    when(store.get(p.ref)).thenAnswer(call->{
      together.await(30,TimeUnit.SECONDS);
      return p.bytes.clone();
    });
    var results=new ArrayList<Object>();
    try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      for(var done:pool.invokeAll(List.<Callable<Object>>of(()->csv.open(p.user,again(p),"one"),()->csv.open(p.user,again(p),"two"))))
        try { results.add(done.get()); }
        catch(ExecutionException refused) { results.add(refused.getCause()); }
    }
    assertThat(results).filteredOn(Map.class::isInstance).hasSize(1);
    assertThat(results).filteredOn(DomainFailure.class::isInstance).singleElement()
        .extracting(f->((DomainFailure)f).code()).isEqualTo("ONB_REVISION_ASSET_SOURCE_CONFLICT");
    assertThat(db.sql("""
        select count(*) from ouf_onboarding.csv_practice p join ouf_onboarding.onboarding_version v on v.onboarding_version_id=p.practice_id
        where p.asset_id=:a and v.state='DRAFT'
        """).param("a",p.asset).query(Integer.class).single()).isOne();
  }
}
