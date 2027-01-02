package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.QuarantineReminders.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class QuarantineRemindersTest {
  private final Instant first=Instant.parse("2026-01-03T08:30:00Z");
  private final UUID practice=UUID.randomUUID(),id=UUID.randomUUID();
  private final Recipient owner=new Recipient("tenant","issuer","alice");
  private final QuarantineChannel channel=mock(QuarantineChannel.class);
  private final JdbcClient db=mock(JdbcClient.class);
  private final QuarantineReminders notices=mock(QuarantineReminders.class);
  private final CanonicalHash hashes=new CanonicalHash(RowJson.JSON);
  private final PrincipalContext human=actor("alice",Set.of(RowModelService.REVIEW));
  private final Group group=new Group("csv-one","Formato",2,first.toString(),List.of());

  @Test void ownerReadsUseTheGatewayAndOnlyTheOnboardingRole() {
    for(boolean udp:List.of(false,true)) {
      var key=new RowControlGateway.Key("tenant","$CSV","ONBOARDING",udp?"UDP":"INGESTION_RUNTIME","QUARANTINE");
      var url=java.net.URI.create("https://gateway/api/internal/v1/"+(udp?"udp/lot-quarantine/ONBOARDING":"ingestion/operations/quarantines"));
      RowControlGateway.validate(key,url,null,udp?"ouf.udp.lot.onboarding.quarantine.read":"ouf.ingestion.onboarding.quarantines.read");
      assertThatThrownBy(()->RowControlGateway.validate(key,url,null,"ouf.udp.lot.onboarding.head.read"))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test void distinctOwnersAndPartitionsRecoverWithoutCountingTheSameReplyTwice() {
    var gateway=mock(RowControlGateway.class);
    var service=new QuarantineReminders(db,mock(RowCsvPractice.class),Optional.of(gateway));
    var lot=RowJson.JSON.createObjectNode().put("partitionKey","part-0");
    lot.putObject("scope").put("tenant","tenant").put("sourceId","csv-one").put("typeCode","T")
        .put("bundleRef","ref").put("bundleVersion","1");
    var p=new Publication(owner,"csv-one",practice,lot);
    var ingestion=RowJson.JSON.createObjectNode().put("contract","ouf.ingestion-quarantine-summary.v1")
        .put("partial",false).put("authorization","AUTHORIZED");
    var rows=ingestion.putArray("items");
    rows.addObject().put("sourceId","csv-one").put("reasonCode","PRIVATE").put("count",3).put("oldestAt",first.toString());
    rows.add(rows.get(0).deepCopy());
    var udp=RowJson.JSON.createObjectNode().put("contract","ouf.lot-quarantine.v1");
    udp.putArray("groups").addObject().put("sourceId","csv-one").put("reason","UDP_CSV_CELL_TOO_LARGE")
        .put("oldestAt",first.toString()).put("count",2).put("cell","PRIVATE");
    when(gateway.quarantines("tenant","csv-one",false,RowJson.JSON.createObjectNode().put("sourceId","csv-one")))
        .thenReturn(summary("csv-one",false,ingestion));
    when(gateway.quarantines("tenant","csv-one",true,lot)).thenThrow(new it.comune.trieste.ouf.onboarding.domain.DomainFailure(
        org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"ONB_API_SOURCE_UNAVAILABLE","",Map.of("retryable",true,"retryAfter",7200)))
        .thenReturn(summary("csv-one",true,udp));
    var partial=service.owners(List.of(p,p));
    assertThat(partial.partial()).isTrue();
    assertThat(partial.retryAfter()).isEqualTo(7200);
    assertThat(partial.items()).extracting(Group::count).containsExactly(3L);
    var complete=service.owners(List.of(p,p));
    assertThat(complete.partial()).isFalse();
    assertThat(complete.items()).extracting(Group::count).containsExactly(3L,2L);
    var unreadable=new Publication(owner,"csv-one",practice,com.fasterxml.jackson.databind.node.MissingNode.getInstance());
    var isolated=service.owners(List.of(unreadable,p));
    assertThat(isolated.partial()).isTrue();
    assertThat(isolated.items()).extracting(Group::count).containsExactly(3L,2L);
    var all=new ArrayList<>(complete.items());
    all.add(group);
    assertThat(new QuarantineChannel.Message("2026-12",PAGE,all).totals()).containsExactlyEntriesOf(Map.of("csv-one",7L));
    assertThat(complete.toString()).doesNotContain("PRIVATE");
    assertThat(summary("csv-one",false,ingestion.put("partial",true).put("authorization","REDACTED")).partial()).isTrue();
    assertThatThrownBy(()->summary("different",true,udp)).isInstanceOf(IllegalArgumentException.class);
  }

  private PrincipalContext actor(String subject,Set<String> scopes) {
    return new PrincipalContext(subject,"tenant",PrincipalContext.ActorType.HUMAN,null,"login","issuer","aud",scopes);
  }

  @Test void perSourceAndReasonAcrossPracticesWithoutExcludedRowsOrFreeText() {
    var rows=List.of(new Entry("csv-one",practice,id,false,first.plusSeconds(5),3,
        "{\"!KEY_MISSING\":2,\"!COLUMN_COUNT\":1,\"!NOT_A_RECORD\":6,\"!IDENTICAL_COPY\":3}"),
        new Entry("csv-one",practice,null,true,first,4,
            "[{\"code\":\"KEY_MISSING\",\"count\":4,\"cells\":[\"PRIVATE\"]}]"),
        new Entry("csv-two",practice,null,true,first,1,"[{\"code\":\"KEY_MISSING\",\"count\":1}]"));
    var items=groups(rows);
    assertThat(items).hasSize(3);
    assertThat(items.toString()).doesNotContain("PRIVATE","!","NOT_A_RECORD","IDENTICAL_COPY");
    assertThat(items.get(1)).isEqualTo(new Group("csv-one",RowCsvRows.Code.KEY_MISSING.text,6,first.toString(),
        List.of("/trusted-human/onboarding/?challenge="+id,"/trusted-human/onboarding/?practice="+practice)));
    assertThat(items.getLast().count()).isOne();
    assertThatThrownBy(()->groups(List.of(new Entry("csv",practice,id,false,first,4,"{\"!KEY_MISSING\":3}"))))
        .isInstanceOf(IllegalStateException.class);
  }

  private QuarantineReminderWorker replica() {
    return new QuarantineReminderWorker(db,notices,Optional.of(channel),hashes,"https://ths.invalid");
  }

  private QuarantineReminderWorker.Work work(String hash,int attempts) {
    return new QuarantineReminderWorker.Work(id,UUID.randomUUID(),owner,"2026-12",true,hash,attempts,
        Instant.now().plusSeconds(60),attempts>128,false,null);
  }

  @Test void restartReconcilesLostResponseWithSameIdentityBeforeAnyResend() {
    var write=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(anyString())).thenReturn(write);
    when(write.update()).thenReturn(1);
    when(channel.current(owner)).thenReturn(Optional.of(human));
    when(notices.current(human)).thenReturn(List.of(group));
    var message=new QuarantineChannel.Message("2026-12","https://ths.invalid"+PAGE,List.of(group));
    String hash=hashes.of(message);
    doThrow(new QuarantineChannel.Unavailable(QuarantineChannel.Dependency.CHANNEL,3600))
        .when(channel).deliver(eq(id),eq(hash),eq(owner),eq(message),any());
    assertThatThrownBy(()->replica().send(work(null,1),channel)).isInstanceOf(QuarantineChannel.Unavailable.class);
    when(channel.delivered(id,hash)).thenReturn(true);
    assertThat(replica().send(work(hash,2),channel)).isEqualTo("DELIVERED");
    verify(channel,times(1)).deliver(eq(id),eq(hash),eq(owner),eq(message),any());
    verify(channel,times(1)).current(owner);
  }

  @Test void noReplayAfterRevocationDriftExhaustionOrLostFence() {
    when(channel.current(owner)).thenReturn(Optional.empty(),Optional.of(actor("other",human.scopes())),
        Optional.of(actor("alice",Set.of())),Optional.of(human));
    for (int i=0;i<3;i++)
      assertThatThrownBy(()->replica().send(work("old",2),channel)).isInstanceOf(SecurityException.class);
    when(notices.current(human)).thenReturn(List.of(group));
    assertThat(replica().send(work("old",3),channel)).isEqualTo("WITHHELD");
    assertThat(replica().send(work(null,129),channel)).isEqualTo("EXHAUSTED");
    when(db.sql(anyString())).thenReturn(mock(JdbcClient.StatementSpec.class,RETURNS_SELF));
    assertThat(replica().send(work(null,4),channel)).isEqualTo("EXHAUSTED");
    verify(channel,never()).deliver(any(),any(),any(),any(),any());
  }
}
