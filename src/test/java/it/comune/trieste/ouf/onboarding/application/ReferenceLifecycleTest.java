package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.ReferenceDiscoveryTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.util.ReflectionTestUtils;

class ReferenceLifecycleTest {
  private final JdbcClient db=mock(JdbcClient.class);
  private final RowCsvPractice csv=mock(RowCsvPractice.class);
  private final RowControlGateway gateway=mock(RowControlGateway.class);
  private final ObjectNode event=fixture("install"), b=(ObjectNode)event.get("binding");
  private final UUID practice=UUID.fromString(b.get("practiceRef").asText()), rule=UUID.fromString(b.get("ruleId").asText());
  private final ReferenceReview.Card card=new ReferenceReview.Card(practice,"t1",b.get("sourceId").asText(),8,1,
      b.get("configurationHash").asText(),Instant.MAX,model(),null,null);
  private final PrincipalContext actor=new PrincipalContext("author","t1",PrincipalContext.ActorType.HUMAN,null,
      "acr","issuer","audience",Set.of(),new PrincipalContext.IdentityClaims(Set.of(),"acr",Set.of(),Instant.now()));
  private final CsvHuman.Reviewer human=new CsvHuman.Reviewer(actor,"ths",Instant.MAX);
  private final ReferencePreparation preparation=new ReferencePreparation(db,csv,"https://v.invalid/","owner","authority");
  private final ReferenceWork work=mock(ReferenceWork.class);
  private final ReferenceReview review=new ReferenceReview(db,null,csv,gateway,null,null);

  @SuppressWarnings({"unchecked","rawtypes"})
  private JdbcClient.StatementSpec statement(String fragment,ResultSet row) throws Exception {
    var stmt=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(contains(fragment))).thenReturn(stmt);
    when(stmt.query(any(RowMapper.class))).thenAnswer(call->{
      var mapped=mock(JdbcClient.MappedQuerySpec.class);
      Object result=row==null?null:call.<RowMapper<?>>getArgument(0).mapRow(row,0);
      when(mapped.optional()).thenReturn(Optional.ofNullable(result));
      when(mapped.list()).thenReturn(result==null?List.of():List.of(result));
      return mapped;
    });
    var bool=mock(JdbcClient.MappedQuerySpec.class);
    when(stmt.query(Boolean.class)).thenReturn(bool);
    when(bool.single()).thenReturn(false);
    when(stmt.update()).thenReturn(1);
    return stmt;
  }

  @ParameterizedTest @ValueSource(strings={"REJECTED","CHANGES_REQUESTED"})
  void d7ClosedBatchCannotBeOfferedAgain(String outcome) throws Exception {
    var candidate=JSON.createObjectNode().put("label","Relazione");
    var draft=fixture("definition");
    draft.remove(List.of("definitionId","revisionId","version"));
    candidate.set("draft",draft);
    var plan=RowCsvTermPlan.reference(candidate,"https://v.invalid/","owner","authority");
    var remote=new RowCsvTermCommandsTest.Semantic();
    for(int i=0;i<5;i++) RowCsvTermCommands.step(plan,remote,doc->{});
    ((ObjectNode)remote.card.at("/items/0")).set("definition_json",RowCsvTermCommands.referenceDefinition(plan.at("/items/0")));
    RowCsvTermCommands.step(plan,remote,doc->{});
    remote.card.put("status","DECIDED");
    ((ObjectNode)remote.card.at("/items/0")).put("decision",outcome).put("comment","Controllare la direzione");
    when(csv.referenceCard(actor,practice,false)).thenReturn(card);
    when(csv.termPermission(eq(actor),anyString(),anyString())).thenReturn(true);
    var row=mock(ResultSet.class);
    when(row.getString(1)).thenReturn(canonical(plan));
    statement("command_hash<>",null);
    statement("select document,version",row);
    when(work.fence()).thenReturn(UUID.randomUUID());
    var close=statement("set completed=true",null);
    var selector=fixture("ReferencePrepareV1");
    var option=JSON.createObjectNode();
    option.set("candidate",candidate);
    assertThrows(IllegalArgumentException.class,()->preparation.prepare(human,card,selector,option,remote,work));
    verify(close).update();
    assertEquals(0,remote.decisions);
    var captured=org.mockito.ArgumentCaptor.forClass(String.class);
    verify(close).param(captured.capture());
    var closed=parseFile(captured.getValue());
    assertEquals("CANCELLED",closed.get("state").asText());
    var next=RowCsvTermPlan.reference(candidate,"https://v.invalid/","owner","authority");
    var owner=mock(RowCsvTermCommands.Gateway.class);
    var page=remote.batch("DECIDED").put("itemsOffset",0);
    page.putArray("items").addObject().put("itemState",outcome).put("rowVersion",5)
        .put("revisionId",plan.at("/items/0/revisionId").asText())
        .putObject("reviewFeedback").put("decision",outcome).put("comment","Controllare la direzione");
    when(owner.command(eq("read"),anyString(),any())).thenReturn(page);
    ReferencePreparation.successor(next,closed,owner);
    assertNotEquals(plan.get("planId"),next.get("planId"));
    assertEquals(plan.get("reviewContextRef"),next.get("reviewContextRef"));
    assertFalse(next.has("batch"));
    assertEquals(5,next.at("/items/0/initialVersion").asInt());
    assertTrue(ReferencePreparation.description(next).contains("Controllare la direzione"));
    ((ObjectNode)page.at("/items/0")).put("revisionId",UUID.randomUUID().toString());
    assertThrows(IllegalArgumentException.class,()->ReferencePreparation.successor(next,closed,owner));
  }

  @Test void d15ExpiredPageAllowsOnlyAdmittedCommand() throws Exception {
    var c=ReferenceBindingTest.read(ReferenceBindingTest.CHOICE);
    var item=ReferenceDoubts.selector(ReferenceBindingTest.read(ReferenceBindingTest.PAGE).at("/items/0"));
    var row=mock(ResultSet.class);
    when(row.getString(1)).thenReturn(canonical(item));
    when(row.getObject(2,UUID.class)).thenReturn(UUID.fromString(c.get("commandKey").asText()));
    when(row.getString(3)).thenReturn(hash(c));
    statement("select selector,command_key",row);
    var doubts=new ReferenceDoubts(db);
    assertEquals(item,doubts.shown(actor,c));
    assertThrows(IllegalArgumentException.class,()->doubts.shown(actor,c.deepCopy().put("commandKey",UUID.randomUUID().toString())));
    var another=c.deepCopy();
    another.set("optionId",item.at("/options/1"));
    assertThrows(IllegalArgumentException.class,()->doubts.shown(actor,another));
    when(row.getObject(2,UUID.class)).thenReturn(null);
    assertEquals("REFERENCE_LIST_EXPIRED",assertThrows(IllegalArgumentException.class,()->doubts.shown(actor,c)).getMessage());
  }

  @Test void d8FrozenBeforeSendIsRecoverable() throws Exception {
    var c=fixture("decision");
    var plan=JSON.createObjectNode().put("state","PUBLISHING");
    plan.set("intent",c);
    var row=mock(ResultSet.class);
    when(row.getString(1)).thenReturn(canonical(plan));
    when(row.getString(2)).thenReturn(hash(c));
    statement("p.intent_key=?",row);
    assertEquals(c,preparation.recover(card,UUID.fromString(c.get("commandKey").asText()),"owner"));
    assertEquals(plan,preparation.submitted(card,c,"owner"));
    assertThrows(IllegalArgumentException.class,()->preparation.submitted(card,c.deepCopy().put("decision","REVOKE"),"owner"));
  }

  @ParameterizedTest @ValueSource(strings={"IN_REVIEW","PROMOTING","REJECTED","WITHDRAWN","BLOCKED"})
  void d9DraftMustNotReachTransport(String phase) throws Exception {
    var row=mock(ResultSet.class);
    when(row.getString(1)).thenReturn(phase);
    statement("csv_transition",row);
    var write=statement("update ouf_onboarding.csv_reference_delivery set state",null);
    var claim=new ReferenceDelivery.Claim(UUID.fromString(event.get("eventId").asText()),UUID.randomUUID(),
        canonical(event),hash(event),1,false);
    ReflectionTestUtils.invokeMethod(new ReferenceDelivery(db,gateway,null,csv),"deliver",claim);
    verifyNoInteractions(gateway);
    verify(write).update();
    if(Set.of("REJECTED","WITHDRAWN","BLOCKED").contains(phase))
      verify(write).param(startsWith("Pratica "));
  }

  private ReferenceReview.Head prior(UUID origin,String state) {
    return new ReferenceReview.Head(UUID.fromString(event.get("decisionRef").asText()),origin,1,"CONFIRM",
        b,"","","",state,false,canonical(ReferenceDelivery.proof(actor)));
  }

  @ParameterizedTest @ValueSource(strings={"REFERENCE_VERSION_CONFLICT","REFERENCE_EVENT_CONFLICT","REFERENCE_AUTHORITY"})
  void d10AbsentConflictReleasesVersion(String reason) throws Exception {
    var row=mock(ResultSet.class);
    when(row.getString(1)).thenReturn(canonical(event));
    when(row.getString(2)).thenReturn(reason);
    statement("select body",row);
    var absent=ReferenceDelivery.lookup(event).retain("eventId","bodyHash").put("status","ABSENT").putNull("state");
    when(gateway.reference(anyString(),anyString(),anyString(),any(),eq(true),any(),isNull())).thenReturn(absent);
    var update=statement("set refused=true",null);
    Object result=ReflectionTestUtils.invokeMethod(review,"lookup",card,prior(practice,"NEEDS_REVIEW"),work);
    boolean correctable="REFERENCE_VERSION_CONFLICT".equals(reason);
    assertEquals(correctable?"ABSENT":"BLOCKED",result.toString());
    verify(update,times(correctable?1:0)).update();
  }

  @Test void d10InvalidReceiptBlocksOnlyItsRuleAndOutagesStillPause() throws Exception {
    var row=mock(ResultSet.class);
    when(row.getString(1)).thenReturn(canonical(event));
    when(row.getString(2)).thenReturn("REFERENCE_VERSION_CONFLICT");
    statement("select body",row);
    var invalid=fixture("receipt").put("eventId",UUID.randomUUID().toString());
    when(gateway.reference(anyString(),anyString(),anyString(),any(),eq(true),any(),isNull()))
        .thenReturn(invalid).thenThrow(new RowDelivery.Transient(60,503));
    var prior=prior(practice,"NEEDS_REVIEW");
    Object result=ReflectionTestUtils.invokeMethod(review,"observe",card,prior,work);
    assertEquals("BLOCKED",result.toString());
    assertThrows(RowDelivery.Transient.class,()->ReflectionTestUtils.invokeMethod(review,"observe",card,prior,work));
    verify(db,never()).sql(contains("set refused=true"));
  }

  @ParameterizedTest @ValueSource(booleans={false,true})
  @SuppressWarnings("unchecked") void d10RequiresCurrentPredecessor(boolean superseded) throws Exception {
    var previous=event.deepCopy();
    b.put("expectedVersion",1);
    event.put("eventId",UUID.randomUUID().toString());
    var row=mock(ResultSet.class);
    when(row.getString(1)).thenReturn(canonical(event));
    when(row.getString(2)).thenReturn("REFERENCE_VERSION_CONFLICT");
    statement("select body",row);
    var query=statement("select q.body",null);
    var body=mock(JdbcClient.MappedQuerySpec.class);
    when(query.query(String.class)).thenReturn(body);
    when(body.optional()).thenReturn(Optional.of(canonical(previous)));
    var absent=ReferenceDelivery.lookup(event).retain("eventId","bodyHash").put("status","ABSENT").putNull("state");
    var receipt=fixture("receipt");
    receipt.withObject("/state").put("status",superseded?"SUPERSEDED":"ACTIVE").put("activeVersion",superseded?2:1);
    when(gateway.reference(anyString(),anyString(),anyString(),any(),eq(true),any(),isNull())).thenReturn(absent,receipt);
    var update=statement("set refused=true",null);
    Object result=ReflectionTestUtils.invokeMethod(review,"lookup",card,prior(practice,"NEEDS_REVIEW"),work);
    assertEquals(superseded?"BLOCKED":"ABSENT",result.toString());
    verify(update,times(superseded?0:1)).update();
  }

  @Test @SuppressWarnings("unchecked") void d11UnopenedIntermediateDoesNotBreakChain() throws Exception {
    var origin=UUID.randomUUID();
    var middle=UUID.randomUUID();
    var m=(ObjectNode)card.model();
    ((ObjectNode)m.at("/plan/leaves/3/target")).set("propertyIri",b.at("/spec/components/0/from"));
    var opening=JSON.createObjectNode();
    opening.putObject("destination").put("mode","REPLACE").put("basePracticeRef",middle.toString());
    var current=new ReferenceReview.Card(practice,"t1",card.source(),8,1,card.config(),Instant.MAX,m,opening,null);
    var base=mock(CsvIdentityPlan.Base.class);
    var start=opening.deepCopy().put("practiceRef",middle.toString()).put("revision",1);
    start.withObject("/destination").put("basePracticeRef",origin.toString());
    when(base.start()).thenReturn(start);
    when(base.model()).thenReturn(m);
    var original=mock(CsvIdentityPlan.Base.class);
    when(original.start()).thenReturn(JSON.createObjectNode().put("practiceRef",origin.toString()).put("revision",1));
    when(original.model()).thenReturn(m);
    var provider=mock(org.springframework.beans.factory.ObjectProvider.class);
    var authority=mock(CsvVersionAuthority.class);
    when(provider.getObject()).thenReturn(authority);
    when(authority.correspondences(any(),any(),any())).thenReturn(JSON.createArrayNode());
    ReflectionTestUtils.setField(review,"correspondences",provider);
    statement("select exists(select from ouf_onboarding.csv_reference_adoption",null);
    statement("insert into ouf_onboarding.csv_reference_adoption",null);
    try(var destinations=mockStatic(CsvVersionDestinations.class)) {
      destinations.when(()->CsvVersionDestinations.referenceBase(eq(db),any(),eq(practice),any())).thenReturn(Optional.of(base));
      destinations.when(()->CsvVersionDestinations.referenceBase(eq(db),any(),eq(middle),any())).thenReturn(Optional.of(original));
      var prior=prior(origin,"DELIVERED");
      prior.binding().put("practiceRef",origin.toString());
      var proposal=new ReferenceReview.Proposal(ReferenceReview.resolve(current,rule,b.get("spec"),1),prior,"",null);
      assertEquals(Boolean.TRUE,ReflectionTestUtils.invokeMethod(review,"corresponds",actor,current,proposal));
      var changed=m.deepCopy();
      ((ObjectNode)changed.at("/plan/leaves/3")).put("dataAccessLabel","changed");
      when(base.model()).thenReturn(changed);
      assertEquals(Boolean.FALSE,ReflectionTestUtils.invokeMethod(review,"corresponds",actor,current,proposal));
    }
  }
}
