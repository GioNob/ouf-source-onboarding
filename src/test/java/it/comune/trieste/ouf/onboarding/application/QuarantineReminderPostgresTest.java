package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static it.comune.trieste.ouf.onboarding.application.QuarantineChannel.*;
import static it.comune.trieste.ouf.onboarding.application.QuarantineReminders.*;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties={"ouf.authorization.ths.public-origin=https://ths.invalid",
    "ouf.onboarding.row-model.csv-resume-initial-ms=3600000"})
@Transactional
class QuarantineReminderPostgresTest {
  @Autowired JdbcClient db;
  @Autowired CanonicalHash hashes;
  private final QuarantineReminders notices=mock(QuarantineReminders.class);
  private final QuarantineChannel channel=mock(QuarantineChannel.class);
  private final UUID id=UUID.randomUUID();
  private final Recipient owner=new Recipient(id.toString(),"issuer","owner");
  private final PrincipalContext user=new PrincipalContext("owner",owner.tenant(),PrincipalContext.ActorType.HUMAN,
      null,"login","issuer","audience",Set.of(RowModelService.REVIEW));

  private void insert(int attempts) {
    db.sql("""
        insert into ouf_onboarding.quarantine_reminder
          (notice_id,tenant_id,issuer,subject_id,period,next_at,attempts,cumulative_attempts,started_at)
        values(?,?,'issuer','owner',%s,'-infinity',?,?,clock_timestamp()-interval '6 hours')
        """.formatted(PERIOD)).param(id).param(owner.tenant()).param(attempts).param(attempts).update();
    when(channel.current(owner)).thenReturn(Optional.of(user));
    when(notices.current(user)).thenReturn(List.of(new Group("csv-one","Formato",3,"2026-01-01T00:00:00Z",List.of())));
  }

  private boolean step() {
    return new QuarantineReminderWorker(db,notices,Optional.of(channel),hashes,"https://ths.invalid").step(channel);
  }
  private void due() {
    db.sql("update ouf_onboarding.quarantine_reminder set next_at='-infinity' where notice_id=?").param(id).update();
  }
  private Map<String,Object> row() {
    return db.sql("""
        select state,attempts,session_no,cumulative_attempts,next_at>clock_timestamp()+interval '59 minutes' paused
        from ouf_onboarding.quarantine_reminder where notice_id=?
        """).param(id).query().singleRow();
  }

  @Test void lostResponseExhaustionAndRestartPreserveKeyAndReconcileBeforeDelivery() {
    insert(127);
    doThrow(new Unavailable(Dependency.CHANNEL,7200)).when(channel).deliver(eq(id),any(),eq(owner),any(),any());
    assertThat(step()).isFalse();
    assertThat(row()).containsEntry("state","EXHAUSTED").containsEntry("attempts",128).containsEntry("paused",true);
    due();
    step();
    assertThat(row()).containsEntry("state","EXHAUSTED").containsEntry("session_no",1L);
    when(channel.healthy(Dependency.CHANNEL)).thenReturn(true);
    due();
    step();
    assertThat(row()).containsEntry("state","PENDING").containsEntry("session_no",2L).containsEntry("attempts",0)
        .containsEntry("cumulative_attempts",128L);
    when(channel.delivered(eq(id),anyString())).thenReturn(true);
    due();
    step();
    assertThat(row()).containsEntry("state","DELIVERED").containsEntry("cumulative_attempts",129L);
    verify(channel,times(1)).deliver(eq(id),any(),eq(owner),any(),any());
    assertThat(db.sql("select event from ouf_onboarding.quarantine_reminder_event where notice_id=? order by event_id")
        .param(id).query(String.class).list()).containsSubsequence("PENDING","CLAIMED","EXHAUSTED","PROBE_CONFIRMED","DELIVERED");
  }

  @Test void summaryWaitSurvivesRestartWithoutSendingAnIncompleteNotice() {
    insert(0);
    var complete=notices.current(user);
    when(notices.current(user)).thenThrow(new Unavailable(Dependency.SUMMARY,7200)).thenReturn(complete);
    assertThat(step()).isFalse();
    assertThat(row()).containsEntry("state","PENDING").containsEntry("paused",true);
    verify(channel,never()).deliver(any(),any(),any(),any(),any());
    due();
    step();
    assertThat(row()).containsEntry("state","DELIVERED");
    verify(channel).deliver(eq(id),any(),eq(owner),any(),any());
  }

  @Test void revocationWhileWaitingPreventsAnotherDelivery() {
    insert(0);
    when(channel.current(owner)).thenThrow(new Unavailable(Dependency.IDENTITY,7200)).thenReturn(Optional.empty());
    assertThat(step()).isFalse();
    assertThat(row()).containsEntry("state","PENDING").containsEntry("paused",true);
    due();
    step();
    assertThat(row()).containsEntry("state","WITHHELD");
    verify(channel,never()).deliver(any(),any(),any(),any(),any());
    verifyNoInteractions(notices);
  }

  @Test void aRestartDoesNotRenewAnElapsedBudget() {
    insert(3);
    db.sql("""
        update ouf_onboarding.quarantine_reminder set dependency='IDENTITY',started_at=clock_timestamp()-interval '25 hours'
        where notice_id=?
        """).param(id).update();
    step();
    assertThat(row()).containsEntry("state","EXHAUSTED").containsEntry("attempts",3);
    verifyNoInteractions(channel);
  }
}
