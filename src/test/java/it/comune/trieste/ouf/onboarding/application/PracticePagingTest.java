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

  @Test @SuppressWarnings("unchecked") void emptyPageHasAnOpaquePositionAndAnAction() {
    var db=mock(JdbcClient.class);
    var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(anyString())).thenReturn(statement);
    var result=mock(JdbcClient.ResultQuerySpec.class);
    when(statement.query()).thenReturn(result);
    var rows=java.util.stream.IntStream.range(0,65).mapToObj(i->Map.<String,Object>of(
        "practice_id",new UUID(0,i),"page_ref",new UUID(1,i),"binding_ref","other")).toList();
    when(result.listOfRows()).thenReturn(rows);
    var actor=TestAuthorization.principal("alice","HUMAN",Set.of(SourceApiConversation.READ)).context();
    var service=spy(new SourceApiConversation(db,null,RowJson.JSON,null,null,null,null,null,null,null,null,true,""));
    var notices=mock(ObjectProvider.class);
    when(notices.getObject()).thenReturn(mock(SourceApiSchemaNotices.class));
    ReflectionTestUtils.setField(service,"schemaNotices",notices);
    doReturn(false).when(service).permitted(any(),anyString(),anyString(),anyString(),anyString());
    var page=service.open(actor,null,null);
    assertThat(page).containsEntry("practices",List.of()).containsEntry("hasMore",true)
        .containsEntry("nextCursor",new UUID(1,63).toString());
    assertThat(page.toString()).doesNotContain(new UUID(0,63).toString()).contains("Leggi altre pratiche");
  }
}
