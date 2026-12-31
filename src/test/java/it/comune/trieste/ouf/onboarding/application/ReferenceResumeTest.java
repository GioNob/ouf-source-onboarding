package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.ReferenceDiscoveryTest.*;
import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

class ReferenceResumeTest {
  final UUID practice=UUID.randomUUID(),rule=UUID.randomUUID();
  final JdbcClient db=mock(JdbcClient.class);
  final JdbcClient.StatementSpec statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
  final RowControlGateway gateway=mock(RowControlGateway.class);
  final PrincipalContext actor=new PrincipalContext("author","tenant",PrincipalContext.ActorType.HUMAN,
      null,"acr","issuer","audience",Set.of(ManagedOnboardingReviewService.READ,ManagedOnboardingReviewService.PREPARE),
      new PrincipalContext.IdentityClaims(Set.of(),"acr",Set.of(),Instant.now()));
  final CsvHuman.Reviewer human=new CsvHuman.Reviewer(actor,"ths",Instant.MAX);
  final ReferenceReview.Card card=new ReferenceReview.Card(practice,"tenant","csv-"+UUID.randomUUID(),8,1,
      hash(model()),Instant.MAX,model(),null,null);

  ReferenceResumeTest() {
    when(db.sql(anyString())).thenReturn(statement);
  }

  @Test void newPublicationRechecksTheOwnersOlderPracticeWithoutSelectingIt() {
    var practices=mock(RowCsvPractice.class);
    var review=spy(new ReferenceReview(db,null,practices,gateway,null,null));
    when(practices.referenceCard(actor,practice,false)).thenReturn(card);
    doReturn(fixture("ReferenceQuestionsV1")).when(review).list(human,practice);
    var active=mock(JdbcClient.MappedQuerySpec.class);
    doReturn(active).when(statement).query(UUID.class);
    when(active.list()).thenReturn(List.of(practice));
    when(active.optional()).thenReturn(Optional.of(practice));
    var label=mock(JdbcClient.MappedQuerySpec.class);
    doReturn(label).when(statement).query(String.class);
    when(label.optional()).thenReturn(Optional.of("A"));
    review.published(human);
    verify(review).list(human,practice);
    when(practices.referenceCard(actor,practice,false)).thenThrow(new SecurityException());
    assertTrue(review.published(human).isEmpty());
    verify(review,times(1)).list(human,practice);
  }

  @Test void scheduledDiscoveryStopsOnLogoutAndCannotReuseThePreviousSession() {
    var review=mock(ReferenceReview.class);
    var scheduler=new ReferenceScheduler(null,db,null);
    var request=new org.springframework.mock.web.MockHttpServletRequest();
    var session=request.getSession();
    var pending=mock(JdbcClient.MappedQuerySpec.class);
    doReturn(pending).when(statement).query(UUID.class);
    when(pending.optional()).thenReturn(Optional.of(practice));
    org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
        new org.springframework.web.context.request.ServletRequestAttributes(request));
    try { scheduler.watch(human,review); }
    finally { org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes(); }
    scheduler.revisit();
    var guard=org.mockito.ArgumentCaptor.forClass(Runnable.class);
    verify(review).revisit(eq(human),eq(practice),guard.capture());
    guard.getValue().run();
    session.invalidate();
    assertThrows(SecurityException.class,guard.getValue()::run);
    scheduler.revisit();
    verifyNoMoreInteractions(review);
    assertThrows(SecurityException.class,()->ReferenceScheduler.next(db,new CsvHuman.Reviewer(actor,"ths",Instant.EPOCH),null));
  }

  private void register() {
    var registered=mock(JdbcClient.MappedQuerySpec.class);
    doReturn(registered).when(statement).query(any(RowMapper.class));
    when(registered.list()).thenReturn(List.of(Map.entry("urn:test:3",rule)));
    var generation=mock(JdbcClient.MappedQuerySpec.class);
    doReturn(generation).when(statement).query(Long.class);
    when(generation.single()).thenReturn(1L);
  }

  @Test void timeSliceBetweenProofAndDefinitionKeepsTheProofAndTheNextCombination() {
    register();
    var keys=fixture("ReferenceKeysPageV1");
    var candidates=fixture("ReferenceCandidatesPageV1");
    var c=(ObjectNode)candidates.at("/items/0");
    c.putArray("from").add("urn:test:3");
    candidates.withArray("items").add(c.deepCopy().put("label","second"));
    var checks=new ArrayList<String>();
    when(gateway.reference(anyString(),anyString(),anyString(),any(),eq(false),any(),any())).thenAnswer(call->{
      ObjectNode body=call.getArgument(3);
      if(body.has("definitionId")) return fixture("pointResult");
      if(body.has("properties")) return candidates;
      if(body.hasNonNull("relationIri")) checks.add(body.get("targetSourceId").asText());
      return keys;
    });
    var saved=new TreeMap<Integer,String>();
    var initial=restart(saved);
    when(initial.yieldDue()).thenAnswer(call->!checks.isEmpty());
    assertThrows(ReferenceWork.MorePages.class,()->new ReferenceDiscovery(db,gateway,null,card,human,initial).find());
    assertEquals("DEFINITION",parseFile(saved.get(-1)).get("stage").asText());
    var resumed=new ReferenceDiscovery(db,gateway,null,card,human,restart(saved)).find();
    assertEquals("second",resumed.get(1).at("/candidate/label").asText());
    assertEquals(2,checks.size());
    var work=new ReferenceWork(db,card,"DISCOVER");
    assertNotEquals(work.scope(1,"owner","a"),work.scope(2,"owner","a"));
    assertNotEquals(work.scope(1,"owner","a"),work.scope(1,"owner","b"));
    assertNotEquals(work.scope(1,"other","a"),work.scope(1,"owner","a"));
  }

  @Test void aSliceEndingBetweenVerificationsDoesNotReplayCompletedOffers() {
    register();
    var keys=fixture("ReferenceKeysPageV1");
    var first=keys.at("/items/0");
    var second=((ObjectNode)first).deepCopy().put("sourceId","csv-"+UUID.randomUUID());
    keys.withArray("items").add(second);
    var candidates=fixture("ReferenceCandidatesPageV1");
    ((ObjectNode)candidates.at("/items/0")).putArray("from").add("urn:test:3");
    var checks=new ArrayList<String>();
    when(gateway.reference(anyString(),anyString(),anyString(),any(),eq(false),any(),any())).thenAnswer(call->{
      ObjectNode body=call.getArgument(3);
      if(body.has("definitionId")) return fixture("pointResult");
      if(body.has("properties")) return candidates;
      if(body.hasNonNull("relationIri")) {
        checks.add(body.get("targetSourceId").asText());
        if(checks.size()==2) throw new ReferenceWork.MorePages();
      }
      return keys;
    });
    var saved=new TreeMap<Integer,String>();
    assertThrows(ReferenceWork.MorePages.class,()->new ReferenceDiscovery(db,gateway,null,card,human,restart(saved)).find());
    var resumed=new ReferenceDiscovery(db,gateway,null,card,human,restart(saved)).find();
    assertEquals(2,resumed.size());
    assertEquals(List.of(first.get("sourceId").asText(),second.get("sourceId").asText(),second.get("sourceId").asText()),checks);
  }

  private ReferenceWork restart(Map<Integer,String> saved) {
    var work=mock(ReferenceWork.class);
    when(work.scope(anyLong(),anyString(),anyString())).thenReturn("scope");
    when(work.load("scope")).thenAnswer(call->saved.values().stream().map(RowJson::parseFile).toList());
    doAnswer(call->{
      ObjectNode step=call.getArgument(1),choice=call.getArgument(2);
      saved.put(-1,canonical(step));
      if(choice!=null) saved.put(step.required("count").intValue(),canonical(choice));
      return null;
    }).when(work).save(eq("scope"),any(),any());
    return work;
  }
}
