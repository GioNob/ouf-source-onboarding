package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class ProtectedLogPagingTest {
  private final OffsetDateTime at=OffsetDateTime.parse("2026-01-01T10:00Z");
  private final Set<String> rights=Set.of("ouf.ths.log.read","ouf.ths.log.aggregate","ouf.ths.log.correlate");
  private final OnboardingService.Actor actor=new OnboardingService.Actor("alice","HUMAN_USER",rights);
  private final ProtectedLogStoreAdapter store=mock(ProtectedLogStoreAdapter.class);
  private final ProtectedLogService logs;

  ProtectedLogPagingTest() {
    var json=new ObjectMapper().findAndRegisterModules();
    var db=mock(JdbcClient.class);
    when(db.sql(anyString())).thenReturn(mock(JdbcClient.StatementSpec.class,RETURNS_SELF));
    logs=new ProtectedLogService(db,json,null,List.of(store),new ProtectedLogAuthorizationGuard(),
        new ProtectedLogRedactionService(),null,new DistinctValuesCursors(json,"",Duration.ofMinutes(15)));
    when(store.search(any())).thenAnswer(call->{
      var q=call.getArgument(0,ProtectedLogStoreAdapter.Query.class);
      int from=q.after()==null?0:Math.toIntExact(UUID.fromString(q.after().logRef().substring(6)).getLeastSignificantBits()+1);
      return at.isBefore(q.to()) ? java.util.stream.IntStream.range(from,Math.min(10_001,from+q.limit())).mapToObj(i->
          Map.<String,Object>of("logRef","audit:"+new UUID(0,i),"timestamp",at,"service","svc")).toList() : List.of();
    });
  }

  private ProtectedLogService.Search query(int size,String cursor) {
    return new ProtectedLogService.Search(at.minusHours(1),at.plusHours(1),null,null,null,null,size,cursor,"incident");
  }

  @Test void maximumPageStillHasAContinuation() {
    var first=logs.search(query(200,null),actor,"auth","c");
    assertThat(first.get("resultCount")).isEqualTo(200);
    assertThat((String)first.get("nextCursor")).isNotBlank();
  }

  @Test void tiedInstantsBeyondTenThousandKeepTheirUniqueOrder() {
    String cursor=null;
    int seen=0;
    do {
      var page=logs.search(query(200,cursor),actor,"fresh","c");
      for(Object row:(List<?>)page.get("items"))
        assertThat(((Map<?,?>)row).get("logRef")).isEqualTo("audit:"+new UUID(0,seen++));
      cursor=(String)page.get("nextCursor");
      assertThat(page.get("partial")).isEqualTo(!cursor.isEmpty());
    } while(!cursor.isEmpty());
    assertThat(seen).isEqualTo(10_001);
  }

  @Test void onlyTheSamePersonAndSearchCanContinue() {
    var next=(String)logs.search(query(1,null),actor,"auth","c").get("nextCursor");
    var changed=new ProtectedLogService.Search(at.minusHours(1),at.plusHours(1),null,null,"different",null,1,next,"incident");
    assertThatThrownBy(()->logs.search(changed,actor,"auth","c")).isInstanceOf(DomainFailure.class);
    var other=new OnboardingService.Actor("bob","HUMAN_USER",rights);
    assertThatThrownBy(()->logs.search(query(1,next),other,"auth","c")).isInstanceOf(DomainFailure.class);
    assertThatThrownBy(()->logs.search(query(1,next+"x"),actor,"auth","c")).isInstanceOf(DomainFailure.class);
    assertThatThrownBy(()->logs.search(query(1,next),new OnboardingService.Actor("alice","HUMAN_USER"),"auth","c"))
        .isInstanceOf(DomainFailure.class);
  }

  @Test void exactBoundaryAndOmittedBucketsAreSeparate() {
    var rows=java.util.stream.IntStream.range(0,200).mapToObj(i->Map.<String,Object>of(
        "logRef","audit:"+new UUID(0,i),"timestamp",at,"eventType","type-"+i)).toList();
    doReturn(rows).when(store).search(any());
    assertThat(logs.search(query(200,null),actor,"auth","c")).containsEntry("partial",false)
        .containsEntry("countLabel","200").containsEntry("nextCursor","");
    var result=logs.aggregate(query(200,null),"eventType",actor,"auth","c");
    assertThat(result).containsEntry("bucketsTruncated",true).containsEntry("partial",true)
        .containsEntry("countLabel","200");
    assertThat((List<?>)result.get("buckets")).hasSize(100);
    assertThat(result.get("buckets").toString()).doesNotContain("almeno");
  }

  @Test void theCursorCarriesNoAuthorityAndExpiresWithTheExistingKeyPolicy() {
    var json=new ObjectMapper();
    var scope=List.of("test","owner");
    var clock=Clock.fixed(at.toInstant(),ZoneOffset.UTC);
    var signer=new DistinctValuesCursors(json,new byte[32],clock,Duration.ofMinutes(1));
    var cursor=signer.issueKeyset(scope,"boundary");
    assertThat(signer.verifyKeyset(scope,cursor)).isEqualTo("boundary");
    assertThatThrownBy(()->signer.verifyKeyset(List.of("other"),cursor)).isInstanceOf(IllegalArgumentException.class);
    var expired=new DistinctValuesCursors(json,new byte[32],Clock.offset(clock,Duration.ofMinutes(1)),Duration.ofMinutes(1));
    assertThatThrownBy(()->expired.verifyKeyset(scope,cursor)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test void lowerBoundsAndLookaheadDoNotBecomeExactCounts() {
    var result=logs.aggregate(query(200,null),"service",actor,"auth","c");
    assertThat(result).containsEntry("sourceCount",200).containsEntry("partial",true);
    assertThat(result.get("buckets").toString()).contains("almeno 200");
    var rows=logs.correlate(new ProtectedLogService.Correlation("correlationId","ref",at.minusHours(1),at.plusHours(1),3,"incident"),actor,"auth","c");
    assertThat(rows).containsEntry("resultCount",3).containsEntry("partial",true);
  }
}
