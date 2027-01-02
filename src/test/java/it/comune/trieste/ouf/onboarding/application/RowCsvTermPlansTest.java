package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowCsvTermPlan.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.time.*;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.TransactionStatus;

/** Persist the journal between separate calls. Real SQL locking is covered by RowCsvPersistenceTest. */
class RowCsvTermPlansTest {
  final PrincipalContext actor=mock(PrincipalContext.class);
  final RowCsvPractice csv=mock(RowCsvPractice.class);
  final UUID challenge=UUID.randomUUID();
  final JdbcClient db=mock(JdbcClient.class);
  final TransactionTemplate tx=mock(TransactionTemplate.class);
  final RowCsvPractice.TermContext context;
  ObjectNode journal;
  String pending;
  final JdbcClient.MappedQuerySpec<Boolean> proof=mock(JdbcClient.MappedQuerySpec.class);

  @SuppressWarnings("unchecked")
  RowCsvTermPlansTest() {
    var columns=JSON.createArrayNode();
    for(int i=0;i<4;i++) columns.addObject().put("use","VALUE");
    context=new RowCsvPractice.TermContext(UUID.randomUUID(),challenge,1,4,"urn:class","a".repeat(64),"binding",columns,true);
    when(csv.termContext(eq(actor),eq(challenge),anyBoolean())).thenReturn(context);
    when(csv.termPermission(eq(actor),anyString(),anyString())).thenReturn(true);
    doAnswer(call->{
      var before=journal;
      try { call.<Consumer<TransactionStatus>>getArgument(0).accept(mock(TransactionStatus.class)); }
      catch(RuntimeException failure) { journal=before; throw failure; }
      return null;
    }).when(tx).executeWithoutResult(any());
    var statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(anyString())).thenReturn(statement);
    when(statement.query(Boolean.class)).thenReturn(proof);
    when(proof.single()).thenReturn(false);
    JdbcClient.MappedQuerySpec<ObjectNode> rows=mock(JdbcClient.MappedQuerySpec.class);
    when(statement.query(org.mockito.ArgumentMatchers.<RowMapper<ObjectNode>>any())).thenReturn(rows);
    when(rows.optional()).thenAnswer(call->Optional.ofNullable(journal).map(ObjectNode::deepCopy));
    when(statement.param(eq("doc"),anyString())).thenAnswer(call->{pending=call.getArgument(1);return statement;});
    when(statement.update()).thenAnswer(call->{
      long v=journal==null?0:journal.required("version").asLong();
      journal=parse(pending.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      assertEquals(v,journal.required("version").asLong());
      journal.put("version",v+1);
      return 1;
    });
  }

  RowCsvTermPlans service() {
    return new RowCsvTermPlans(csv,db,tx,"https://example.org/ouf/","owner-ente","authority-ente");
  }

  @Test void adoptedDraftUsesTheSameReviewWithoutExposingThePrivateJournal() {
    var f=CsvDiscoveryOffersTest.fixture();
    var iri="urn:"+"é".repeat(1022);
    f.withObject("/delivery/discoveryUpdate/offer").put("semanticId",iri);
    f.withObject("/assessmentResponse/terms/1").put("semanticId",iri);
    f.withObject("/view/columns/0").put("label","𐐀".repeat(90));
    var u=CsvDiscoveryDelivery.parse(f.withObject("/delivery"));
    var query=u.query("t1");
    var verified=u.verify(query,CsvDiscoveryOffersTest.proof(f,query),Instant.parse("2026-12-30T10:00:00Z"));
    // A generic permission is insufficient, including when a different analysis is allowed.
    var analysis=verified.required("analysisId").asText();
    when(csv.adoptionPermission(actor,analysis)).thenReturn(false);
    assertThrows(SecurityException.class,()->service().discovery(actor,context,1,verified));
    when(csv.adoptionPermission(actor,analysis)).thenReturn(true);
    var request=service().discovery(actor,context,1,verified);
    assertEquals(iri,journal.at("/items/0/create/semanticId").asText());
    assertEquals(request.toString(),journal.path("targetRequestId").textValue());
    var card=service().handle(actor,challenge,"get",null,null);
    verify(csv,times(3)).adoptionPermission(actor,analysis);
    assertEquals("PREPARING",card.path("state").textValue());
    assertEquals(verified.get("label"),card.at("/columns/0/label"));
    assertEquals(verified.get("definition"),card.at("/columns/0/description"));
    assertFalse(card.path("canDecide").asBoolean());
    assertFalse(card.toString().contains("assessRef"));
    when(csv.adoptionPermission(actor,analysis)).thenReturn(false);
    var remote=mock(RowCsvTermCommands.Gateway.class);
    assertEquals("REVOKED",advance(remote).get("reason").asText());
    verifyNoInteractions(remote);
    assertThrows(RuntimeException.class,()->service().discovery(actor,context,1,verified));
  }

  void seed(ObjectNode plan) {
    journal=plan.deepCopy().put("challenge",challenge.toString()).put("binding","binding")
        .put("practiceVersion",1).put("version",1);
  }

  ObjectNode request() {
    return JSON.createObjectNode().put("requestId",UUID.randomUUID().toString()).put("contract",CONTRACT)
        .put("expectedVersion",journal==null?0:journal.path("version").asLong());
  }

  ObjectNode advance(RowCsvTermCommands.Gateway remote) {
    return service().handle(actor,challenge,"advance",RowCsvTermCommands.payload(request()),remote);
  }

  private UUID renewedReview(PrincipalContext session) {
    var current=UUID.randomUUID();
    var renewed=new RowCsvPractice.TermContext(context.practice(),current,3,4,context.domain(),
        context.basis(),context.binding(),context.columns(),true);
    when(csv.termContext(eq(session),eq(current),anyBoolean())).thenReturn(renewed);
    when(csv.termPermission(session,"review","READ")).thenReturn(true);
    when(proof.single()).thenReturn(true);
    return current;
  }

  @Test void newSessionContinuesWithTheFirstUnfinishedItemAfterTwoExpiries() throws Exception {
    var path=new RowCsvTermVectorTest();
    path.step("read-context");
    path.step("create-0","read-create-0");
    seed(path.p);
    var first=journal.at("/items/0").deepCopy();
    var session=mock(PrincipalContext.class);
    var current=renewedReview(session);
    when(csv.termPermission(eq(session),anyString(),anyString())).thenReturn(true);
    path.server.queue.addAll(List.of("create-1","read-create-1"));
    var result=service().handle(session,current,"advance",RowCsvTermCommands.payload(request()),path.server.gateway);
    assertEquals(path.p.get("planId"),result.get("planId"));
    assertEquals(first,journal.at("/items/0"));
    assertTrue(journal.at("/items/1").has("created"));
    assertTrue(path.server.queue.isEmpty());
  }

  @Test void renewalRequiresConfirmationForAnUnsentChoice() throws Exception {
    var path=new RowCsvTermVectorTest();
    path.ready();
    path.choose("APPROVED");
    seed(path.p);
    var session=mock(PrincipalContext.class);
    var current=renewedReview(session);
    var remote=mock(RowCsvTermCommands.Gateway.class);
    var result=service().handle(session,current,"get",null,remote);
    assertEquals("READY",result.path("state").asText());
    assertTrue(result.path("reconfirm").asBoolean());
    assertFalse(result.has("choice"));
    verifyNoInteractions(remote);
  }

  @Test void freshSessionReconcilesOnAnUnchangedRenewedReview() throws Exception {
    var path=new RowCsvTermVectorTest();
    path.ready();
    path.choose("APPROVED");
    seed(path.p.put("sent",true));
    var session=mock(PrincipalContext.class);
    var current=renewedReview(session);
    var read=service().handle(session,current,"get",null,path.server.gateway);
    assertEquals(current.toString(),read.path("originalChallenge").asText());
    path.server.queue.add("card-DECIDED-APPROVED");
    var result=service().handle(session,current,"advance",RowCsvTermCommands.payload(request()),path.server.gateway);
    assertEquals("REFRESHING",result.path("state").asText());
    assertTrue(result.path("published").asBoolean());
    assertFalse(result.has("detached"));
    assertEquals(3,journal.path("practiceVersion").asInt());
    assertTrue(path.server.queue.isEmpty());
  }

  @Test void verifiedTargetsSurviveCatalogOutageWithoutAnotherHumanRead() throws Exception {
    var path=new RowCsvTermVectorTest();
    path.ready();
    path.choose("APPROVED");
    path.step(RowCsvTermVectorTest.OPEN,"decision-APPROVED","card-DECIDED-APPROVED");
    seed(path.p);
    path.server.queue.add("published-3");
    when(csv.requestTargets(eq(actor),eq(context),any())).thenThrow(
        new RowCsvTermCommands.Refusal("WAITING",Duration.ofHours(4))).thenReturn(mock(Runnable.class));
    assertEquals("WAITING",advance(path.server.gateway).path("reason").asText());
    assertTrue(journal.has("verifiedTargets"));
    journal.put("retryAt",Instant.EPOCH.toString());
    assertTrue(advance(path.server.gateway).path("awaitingCsv").asBoolean());
    assertFalse(journal.has("verifiedTargets"));
  }

  @Test void catalogRebuiltAtTheHandoffIsAWait() throws Exception {
    var path=new RowCsvTermVectorTest();
    path.ready();
    path.choose("APPROVED");
    path.step(RowCsvTermVectorTest.OPEN,"decision-APPROVED","card-DECIDED-APPROVED");
    seed(path.p);
    path.server.queue.add("published-3");
    var enqueue=mock(Runnable.class);
    doThrow(new RowDelivery.Transient(0)).doNothing().when(enqueue).run();
    when(csv.requestTargets(eq(actor),eq(context),any())).thenReturn(enqueue);
    var waiting=advance(path.server.gateway);
    assertEquals("WAITING",waiting.path("reason").asText());
    assertEquals("REFRESHING",waiting.path("state").asText());
    assertTrue(journal.has("verifiedTargets") && !journal.has("meaningTargets") && !journal.has("busyUntil"));
    journal.put("retryAt",Instant.EPOCH.toString());
    assertTrue(advance(path.server.gateway).path("awaitingCsv").asBoolean());
    assertFalse(journal.has("verifiedTargets"));
  }

  @Test void publishedGroupReturnsToTheCsvExactlyOnce() throws Exception {
    var path=new RowCsvTermVectorTest();
    path.ready();
    path.choose("APPROVED");
    path.step(RowCsvTermVectorTest.OPEN,"decision-APPROVED","card-DECIDED-APPROVED");
    seed(path.p);
    var enqueue=mock(Runnable.class);
    when(csv.requestTargets(eq(actor),eq(context),any())).thenReturn(enqueue);
    path.server.queue.add("published-3");
    var original=RowCsvTermCommands.payload(request());
    var result=service().handle(actor,challenge,"advance",original,path.server.gateway);
    assertTrue(result.path("published").asBoolean());
    assertTrue(result.path("awaitingCsv").asBoolean());
    assertFalse(result.has("decisionProof") || result.has("meaningTargets"));
    assertEquals(3,journal.at("/meaningTargets/columns").size());
    assertEquals(result,service().handle(actor,challenge,"advance",original,path.server.gateway));
    verify(enqueue,times(1)).run();
    verify(csv).requestTargets(actor,context,(ObjectNode)journal.get("meaningTargets"));
    assertTrue(path.server.queue.isEmpty());
  }

  @Test void outageAndRestartThenRecoveryOrCancellation() throws Exception {
    var path=new RowCsvTermVectorTest();
    seed(path.p);
    var remote=mock(RowCsvTermCommands.Gateway.class);
    when(remote.command(anyString(),anyString(),any())).thenThrow(new RowCsvTermCommands.Refusal("WAITING",Duration.ofHours(3)));
    var wait=advance(remote);
    assertEquals("WAITING",wait.path("reason").asText());
    assertEquals(1,wait.get("attempt").asInt());
    assertEquals(wait,advance(remote));
    verify(remote,times(1)).command(anyString(),anyString(),any());
    journal.put("since",Instant.now().minus(Duration.ofHours(4)).toString()).put("retryAt",Instant.EPOCH.toString());
    path.server.queue.add("read-context");
    assertFalse(advance(path.server.gateway).has("reason"));
    assertTrue(journal.has("maxItems"));
    advance(remote);
    var cancel=RowCsvTermCommands.payload(request().put("cancel",true));
    assertEquals("CANCELLED",service().handle(actor,challenge,"advance",cancel,remote).path("state").asText());
    assertThrows(IllegalArgumentException.class,()->advance(remote));
    verify(remote,times(2)).command(anyString(),anyString(),any());
  }

  @Test void searchAndReuseRequireReviewBeforeReadingPublishedTerms() {
    var remote=mock(RowCsvTermCommands.Gateway.class);
    when(csv.termPermission(actor,"review","READ")).thenReturn(false);
    var query=request().put("query","posti");
    var reuse=request().put("ordinal",1).put("revisionId",UUID.randomUUID().toString()).put("refresh",true);
    for(var body:List.of(query,reuse))
      assertThrows(SecurityException.class,()->service().handle(actor,challenge,"save",RowCsvTermCommands.payload(body),remote));
    verifyNoInteractions(remote);
  }

  @Test void reuseIsDurableBeforeTheFirstPublishedRead() throws Exception {
    var path=new RowCsvTermVectorTest();
    var revision=path.server.cases.get("published-3").at("/response/terms/0/revisionId");
    var remote=mock(RowCsvTermCommands.Gateway.class);
    var body=request().put("ordinal",1).put("refresh",true);
    body.set("revisionId",revision);
    service().handle(actor,challenge,"save",RowCsvTermCommands.payload(body),remote);
    verifyNoInteractions(remote);
    when(remote.published(List.of(revision.asText()))).thenThrow(new RowCsvTermCommands.Refusal("WAITING",Duration.ZERO));
    assertEquals("WAITING",advance(remote).get("reason").asText());
    assertEquals(revision,journal.at("/items/0/revisionId"));
    assertTrue(service().handle(actor,challenge,"get",null,remote).path("canDetach").asBoolean());
  }

  @Test void dispatchAfterLongWaitButNeverAfterRevocation() throws Exception {
    seed(new RowCsvTermVectorTest().p);
    var remote=mock(RowCsvTermCommands.Gateway.class);
    journal.put("since",Instant.EPOCH.toString()).put("attempt",7).put("reason","WAITING");
    var path=new RowCsvTermVectorTest();
    path.server.queue.add("read-context");
    assertFalse(advance(path.server.gateway).has("reason"));
    assertFalse(journal.has("alertOpen"));
    seed(new RowCsvTermVectorTest().p);
    journal.put("since",Instant.EPOCH.toString()).put("attempt",129).put("reason","WAITING").put("alertOpen",true);
    when(csv.termPermission(actor,"approval.request","COMMAND")).thenReturn(false);
    assertEquals("REVOKED",advance(remote).get("reason").asText());
    assertFalse(journal.has("alertOpen"));
    verifyNoInteractions(remote);
  }

  @Test void snakeCaseSearchUsesVerifiedProperties() throws Exception {
    var path=new RowCsvTermVectorTest();
    var hits=JSON.createArrayNode();
    for(var term:path.server.cases.get("published-3").at("/response/terms"))
      hits.addObject().set("revision_id",term.get("revisionId"));
    var remote=mock(RowCsvTermCommands.Gateway.class);
    when(remote.search("posti",context.domain())).thenReturn(hits);
    path.server.queue.add("published-3");
    when(remote.published(anyList())).thenAnswer(call->path.server.gateway.published(call.getArgument(0)));
    var result=service().handle(actor,challenge,"save",RowCsvTermCommands.payload(request().put("query","posti")),remote);
    assertEquals("Posti per spettatori",result.at("/results/items/0/label").asText());
    assertEquals(3,result.at("/results/items").size());
    assertFalse(result.requiredAt("/results/mayBeIncomplete").asBoolean());
  }

  @Test void searchResponseMatchesTheReviewPageEvenAfterDeduplication() throws Exception {
    var expected=JSON.readTree(getClass().getResourceAsStream("/ths-responses.json")).required("termSearch");
    var remote=mock(RowCsvTermCommands.Gateway.class);
    String id="11111111-1111-4111-8111-111111111111";
    var hits=JSON.createArrayNode();
    for(int i=0;i<100;i++) hits.addObject().put("revisionId",id);
    when(remote.search("Capienza",context.domain())).thenReturn(hits);
    var page=JSON.createObjectNode();
    page.putArray("missing");
    var term=page.putArray("terms").addObject().put("revisionId",id).put("status","ACTIVE").put("artifactType","PROPERTY");
    term.putObject("label").put("it","Capienza");
    term.putObject("description").put("it","Numero di posti");
    when(remote.published(List.of(id))).thenReturn(page);
    var result=service().handle(actor,challenge,"save",RowCsvTermCommands.payload(request().put("query","Capienza")),remote);
    assertEquals(expected.required("results"),result.required("results"));
  }

  @Test void searchLimitCountsHitsBeforeDeduplicationAndFiltering() {
    var remote=mock(RowCsvTermCommands.Gateway.class);
    var hits=JSON.createArrayNode();
    when(remote.search("posti",context.domain())).thenReturn(hits);
    var empty=RowCsvTermPlans.search(remote,context.domain(),"posti");
    assertTrue(empty.required("items").isArray());
    assertFalse(empty.required("mayBeIncomplete").asBoolean());
    String id=UUID.randomUUID().toString();
    var page=JSON.createObjectNode();
    page.putArray("missing");
    page.putArray("terms").addObject().put("revisionId",id).put("status","RETIRED");
    when(remote.published(List.of(id))).thenReturn(page);
    for(int i=0;i<100;i++) hits.addObject().put("revisionId",id);
    var full=RowCsvTermPlans.search(remote,context.domain(),"posti");
    assertTrue(full.required("items").isEmpty());
    assertTrue(full.required("mayBeIncomplete").asBoolean());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"REJECTED","CHANGES_REQUESTED","APPROVED"})
  void concurrentDecisionEndsPlanWithoutAnotherWrite(String choice) throws Exception {
    var path=new RowCsvTermVectorTest();
    path.ready();
    path.choose("REJECTED");
    seed(path.p.put("sent",true));
    var other=path.server.cases.get("card-DECIDED-"+choice).required("response").deepCopy();
    if("REJECTED".equals(choice)) ((ObjectNode)other.at("/items/3")).put("comment","Proposta troppo generica");
    var remote=mock(RowCsvTermCommands.Gateway.class);
    when(remote.card(anyString())).thenReturn(other);
    var result=advance(remote);
    assertEquals("CSV_TERM_DECISION_CONFLICT",result.path("correction").asText());
    assertTrue(result.path("canEdit").asBoolean());
    assertFalse(result.has("reconciling") || journal.has("decisionProof"));
    verify(remote).card(anyString());
    verifyNoMoreInteractions(remote);
    var next=request().put("ordinal",0).put("refresh",true).put("revisionId",UUID.randomUUID().toString());
    var fresh=service().handle(actor,challenge,"save",RowCsvTermCommands.payload(next),remote);
    assertNotEquals(result.get("planId"),fresh.get("planId"));
  }

  @Test void validDecisionForAnotherContentHashCannotBeOurReceipt() throws Exception {
    var path=new RowCsvTermVectorTest();
    path.ready();
    path.choose("REJECTED");
    seed(path.p.put("sent",true));
    var other=(ObjectNode)path.server.cases.get("card-DECIDED-REJECTED").required("response").deepCopy();
    other.put("target_content_hash","f".repeat(64));
    var remote=mock(RowCsvTermCommands.Gateway.class);
    when(remote.card(anyString())).thenReturn(other);
    assertEquals("CSV_TERM_DECISION_CONFLICT",advance(remote).path("correction").asText());
    assertEquals(path.p.get("hash"),journal.get("hash"));
    assertFalse(journal.has("decisionProof"));
  }

  @Test void mismatchedManifestOrReceiptCannotMasqueradeAsConcurrency() throws Exception {
    var path=new RowCsvTermVectorTest();
    path.ready();
    path.choose("REJECTED");
    var other=path.server.cases.get("card-DECIDED-REJECTED").required("response").deepCopy();
    ((ObjectNode)other.at("/items/0")).put("comment","Altra motivazione");
    var remote=mock(RowCsvTermCommands.Gateway.class);
    when(remote.card(anyString())).thenReturn(other);
    seed(path.p.put("sent",true));
    journal.put("decisionReceipt","owned");
    assertEquals("CSV_TERM_INTEGRITY",advance(remote).path("reason").asText());
    seed(path.p);
    ((ObjectNode)other.at("/items/2")).put("semantic_id","another");
    assertEquals("CSV_TERM_INTEGRITY",advance(remote).path("reason").asText());
    assertFalse(journal.has("conflictingCard"));
  }

  @Test void rejectedDraftCanBeCorrectedAndKeepsEvidence() throws Exception {
    var path=new RowCsvTermVectorTest();
    path.step("read-context");
    seed(path.p);
    var remote=mock(RowCsvTermCommands.Gateway.class);
    when(remote.command(anyString(),anyString(),any())).thenThrow(new IllegalArgumentException("SEMANTIC_ID_CONFLICT"));
    var result=advance(remote);
    assertEquals("CSV_TERM_DUPLICATE",result.get("correction").asText());
    assertTrue(result.path("canEdit").asBoolean() && result.has("columns"));
    assertTrue(journal.has("pending"));
    var changed=request();
    changed.putArray("columns").add(path.p.withObject("/columns/0").put("label","Nuovo nome"));
    assertEquals("EDITING",service().handle(actor,challenge,"save",RowCsvTermCommands.payload(changed),remote).get("state").asText());
  }

  @Test void firstPublicationIsNotThePinForASecondFile() throws Exception {
    var path=new RowCsvTermVectorTest();
    var first=path.server.cases.get("published-3").at("/response/terms/0");
    var remote=mock(RowCsvTermCommands.Gateway.class);
    var body=request().put("ordinal",1).put("refresh",true);
    body.set("revisionId",first.get("revisionId"));
    service().handle(actor,challenge,"save",RowCsvTermCommands.payload(body),remote);
    var page=JSON.createObjectNode();
    page.putArray("missing");
    page.putArray("terms").add(first);
    when(remote.published(List.of(first.get("revisionId").asText()))).thenReturn(page);
    var current=UUID.randomUUID().toString();
    when(csv.requestTargets(eq(actor),eq(context),any())).thenAnswer(call->{
      ObjectNode targets=call.getArgument(2);
      assertFalse(targets.has("publicationSetId"),"only the current catalog lookup can pin the selection");
      targets.put("publicationSetId",current);
      return mock(Runnable.class);
    });
    assertTrue(advance(remote).path("awaitingCsv").asBoolean());
    assertEquals(current,journal.at("/meaningTargets/publicationSetId").asText());
    assertEquals(first.get("revisionId"),journal.at("/meaningTargets/columns/0/revisionId"));
    verify(remote,never()).command(any(),any(),any());
  }

  @Test void replacedCsvReconcilesOriginalDecisionWithoutApplyingItToNewColumns() throws Exception {
    var path=new RowCsvTermVectorTest();
    path.ready();
    path.choose("APPROVED");
    seed(path.p.put("sent",true));
    journal.put("challenge",UUID.randomUUID().toString()).put("practiceVersion",0);
    when(csv.termPermission(actor,"review","READ")).thenReturn(false);
    assertThrows(SecurityException.class,()->advance(path.server.gateway));
    when(csv.termPermission(actor,"review","READ")).thenReturn(true);
    when(csv.termPermission(actor,"publish","COMMAND")).thenReturn(false);
    path.server.queue.add("card-DECIDED-APPROVED");
    var result=advance(path.server.gateway);
    assertTrue(result.path("published").asBoolean());
    assertTrue(result.path("canEdit").asBoolean());
    assertFalse(result.has("awaitingCsv"));
    assertTrue(journal.has("decisionProof"));
    verify(csv,never()).requestTargets(any(),any(),any());
    assertTrue(path.server.queue.isEmpty());
  }
}
