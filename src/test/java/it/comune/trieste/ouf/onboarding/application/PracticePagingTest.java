package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.authorization.TestAuthorization;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.util.ReflectionTestUtils;

class PracticePagingTest {
  @Test void cataloguesUseCollectionNamesEvenWithTiedTitlesAndChanges() {
    var db=mock(JdbcClient.class);
    var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(anyString())).thenReturn(statement);
    var result=mock(JdbcClient.ResultQuerySpec.class);
    when(statement.query()).thenReturn(result);
    var service=spy(new SourceApiService(db,RowJson.JSON,null,null,null,"owner"));
    var input=RowJson.JSON.createObjectNode();
    var columns=input.putArray("collections");
    for(int i=10000;i>=0;i--) columns.addObject().put("collection","c"+(10000+i)).put("title","same")
        .put("schemaVersion","1").put("fieldsSha256","a".repeat(64));
    var entries=new ArrayList<>(SourceApiSchema.catalogue(input,RowJson.JSON));
    doReturn(entries).when(service).readCatalogue(anyString(),anyString(),anyString());
    doReturn(Map.of()).when(service).prepareArguments(anyString(),anyString(),any());
    String binding="gateway://sources/lab";
    var first=service.collections("tenant","alice",binding,50,null,"first");
    assertThat(first).containsEntry("nextCursor","c10002").containsEntry("hasMore",true)
        .containsEntry("catalogue",Map.of("total",10001,"unbound",10001L));
    entries.removeFirst();
    var second=service.collections("tenant","alice",binding,50,(String)first.get("nextCursor"),"second");
    assertThat(second).containsEntry("nextCursor","c10005");
    var last=service.collections("tenant","alice",binding,50,"c19999","last");
    assertThat(last).containsEntry("hasMore",false).containsEntry("nextCursor",null);
    assertThat((List<?>)last.get("collections")).hasSize(1);
    assertThatThrownBy(()->service.collections("tenant","alice",binding,50,"not a cursor!","rejected"))
        .isInstanceOf(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class);
  }

  @Test void longScanStopsAtTheExtraAuthorizedRow() {
    var queries=new java.util.concurrent.atomic.AtomicInteger();
    var visible=PageWindow.visible(0,64,4,after->{
      queries.incrementAndGet();
      return java.util.stream.IntStream.rangeClosed(after+1,after+64).boxed().toList();
    },(Integer id)->id,id->id%3000==0);
    assertThat(visible).containsExactly(3000,6000,9000,12000);
    assertThat(queries.get()).isEqualTo(188);
  }

  @Test void onlyVisiblePracticesDetermineTheEntireResponse() {
    for(int count:new int[]{0,1,3,4}) {
      var expected=open(count,0);
      if(count==0) assertThat(expected).containsEntry("state","EMPTY");
      if(count==1) assertThat(expected).containsEntry("practiceRef",new UUID(0,1000).toString());
      if(count==3) assertThat(expected).containsEntry("hasMore",false).doesNotContainKey("nextCursor");
      if(count==4) assertThat(expected).containsEntry("nextCursor",new UUID(1,3000).toString());
      for(int hidden:new int[]{64,65,129})
        assertThat(open(count,hidden)).as("%d visible, gaps of %d",count,hidden).isEqualTo(expected);
    }
  }

  @SuppressWarnings("unchecked")
  private Map<String,Object> open(int visible,int gap) {
    var db=mock(JdbcClient.class);
    var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(anyString())).thenReturn(statement);
    var result=mock(JdbcClient.ResultQuerySpec.class);
    when(statement.query()).thenReturn(result);
    var rows=new ArrayList<Map<String,Object>>();
    for(int n=0;n<=visible;n++) {
      if(n>0) rows.add(Map.of("practice_id",new UUID(0,1000*n),"page_ref",new UUID(1,1000*n),
          "binding_ref","mine","credential_state","CREDENTIAL_REQUIRED","version",1,
          "credential_expires_at",new java.sql.Timestamp(0)));
      for(int i=1;i<=gap;i++) rows.add(Map.of("practice_id",new UUID(0,1000*n+i),
          "page_ref",new UUID(1,1000*n+i),"binding_ref",i==1?"mine":"other"));
    }
    var cursor=new java.util.concurrent.atomic.AtomicReference<UUID>();
    when(statement.param(eq("after"),any(),anyInt())).thenAnswer(call->{
      cursor.set(call.getArgument(1));
      return statement;
    });
    when(result.listOfRows()).thenAnswer(call->rows.stream().filter(r->cursor.get()==null
        || ((UUID)r.get("practice_id")).compareTo(cursor.get())>0).limit(64).toList());
    var actor=TestAuthorization.principal("alice","HUMAN",Set.of(SourceApiConversation.READ)).context();
    var service=spy(new SourceApiConversation(db,null,RowJson.JSON,null,null,null,null,null,null,null,null,true,""));
    var notices=mock(ObjectProvider.class);
    when(notices.getObject()).thenReturn(mock(SourceApiSchemaNotices.class));
    ReflectionTestUtils.setField(service,"schemaNotices",notices);
    doReturn(true).when(service).permitted(any(),anyString(),anyString(),eq("mine"),anyString());
    doReturn(false).when(service).permitted(any(),anyString(),anyString(),eq("other"),anyString());
    // The first selection is readable but the second one was revoked.
    doAnswer(call->call.<UUID>getArgument(0).getLeastSignificantBits()%1000==0?List.of():
        List.of(Map.of("source_id","mine"),Map.of("source_id","other"))).when(service).selection(any());
    return service.open(actor,null,null);
  }
}
