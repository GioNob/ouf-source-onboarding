package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class CsvDiscoveryOffersTest {
  static ObjectNode fixture() {
    try(var in=CsvDiscoveryOffersTest.class.getResourceAsStream("/discovery/offers-v2.json")) {
      return parse(in.readAllBytes());
    } catch(Exception failure) { throw new AssertionError(failure); }
  }
  final ObjectNode f=fixture();
  final ObjectNode body=f.withObject("/delivery");
  final Instant now=Instant.parse("2026-12-30T10:00:00Z");
  final UUID offer=UUID.fromString(f.at("/recorded/offerId").textValue());

  static ObjectNode proof(ObjectNode f,ObjectNode query) {
    var shown=f.at("/view/columns/0");
    var reply=JSON.createObjectNode().put("requestHash",hash(query));
    for(var key:List.of("label","definition","providerName")) reply.set(key,shown.get(key));
    reply.set("assessment",f.get("assessmentResponse"));
    reply.set("context",f.get("adoptionContext"));
    reply.set("analysisId",f.at("/adoption/analysisId"));
    return reply;
  }

  @Test void externalIriUsesUtf8Bytes() {
    var iri="urn:"+"é".repeat(1022);
    var candidate=body.withObject("/discoveryUpdate/offer").put("semanticId",iri);
    f.withObject("/assessmentResponse/terms/1").put("semanticId",iri);
    var delivery=CsvDiscoveryDelivery.parse(body);
    var query=delivery.query("t1");
    assertThat(delivery.verify(query,proof(f,query),now).path("semanticId").asText()).isEqualTo(iri);
    candidate.put("semanticId",iri+"x");
    assertThatThrownBy(()->CsvDiscoveryDelivery.parse(body)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test void verifiedLabelKeepsNinetyUnicodeCharacters() {
    var delivery=CsvDiscoveryDelivery.parse(body);
    var query=delivery.query("t1");
    var label="𐐀".repeat(90);
    var reply=proof(f,query).put("label",label);
    var verified=delivery.verify(query,reply,now);
    assertThat(delivery.state().column(1,offer,verified,now).path("label").asText()).isEqualTo(label);
    reply.put("label",label+"x");
    assertThatThrownBy(()->delivery.verify(query,reply,now)).hasMessage("DISCOVERY_OFFER_INVALID");
  }

  @Test void ownerDocumentsAndCanonicalDigests() throws Exception {
    var peer=parse(getClass().getResourceAsStream("/discovery/owner-proof-tenant.json").readAllBytes());
    var missing=body.deepCopy();
    missing.set("discoveryUpdate",f.get("noMatch"));
    var none=CsvDiscoveryDelivery.parse(missing);
    assertThat(none.query("t1")).isEqualTo(peer.get("completeQuery"));
    none.verify(none.query("t1"),peer.withObject("/complete"),now);
    var original=parse(getClass().getResourceAsStream("/discovery/external-v2.json").readAllBytes());
    var u=CsvDiscoveryDelivery.parse(body);
    assertThat(u.update().get("evidenceHash")).isEqualTo(original.at("/metadata/evidenceHash"));
    assertThat(hash(original.withObject("/metadata").without("evidenceHash"))).isEqualTo(u.update().get("evidenceHash").asText());
    assertThat(hash(original.get("configurationBasis"))).isEqualTo(u.update().get("configurationHash").asText());
    assertThat(hash(original.get("batchBasis")).substring(7)).isEqualTo(body.get("batchId").asText());
    var intent=RowIntent.original("PROPOSE",body);
    assertThat(RowIntent.query(f.get("reconcile"))).isEqualTo(intent);
    assertThat(CsvDiscoveryOffers.unknown(intent)).isEqualTo(f.get("unknown"));
    for(var pair:Map.of("profile","profileDigest","catalog","catalogHash","analysisBasis","analysisId").entrySet())
      assertThat(hash(f.at("/inputs/"+pair.getKey())).substring(7)).isEqualTo(f.findValue(pair.getValue()).asText());
    assertThat(hash(f.get("originBasis")).substring(7)).isEqualTo(f.at("/targets/originBasisHash").asText());
    assertThat(canonical(u.receipt(offer,12))).isEqualTo(canonical(f.get("recorded")));
    var query=u.query("t1");
    assertThat(query).isEqualTo(peer.get("query"));
    assertThat(proof(f,query)).isEqualTo(peer.get("verified"));
    var verified=u.verify(query,proof(f,query),now);
    var column=u.state().column(1,offer,verified,now);
    assertThat(canonical(CsvDiscoveryOffers.view(u.challenge(),2,7,12,false,List.of(column)))).isEqualTo(canonical(f.get("view")));
    assertThat(canonical(column)).doesNotContain("assessRef","semanticId","bindingHash","candidateId");
    var choice=CsvDiscoveryDecision.parse(u.challenge(),JSON.writeValueAsBytes(f.get("decision")));
    assertThat(choice.receipt(CsvDiscoveryOffers.State.TERM_REVIEW_REQUIRED,
        UUID.fromString(f.at("/requested/requestId").asText()))).isEqualTo(f.get("requested"));
  }

  @Test void sameFitInstantPreservesBothWireDigests() throws Exception {
    var reply=parse(getClass().getResourceAsStream("/discovery/owner-proof-tenant.json").readAllBytes()).withObject("/verified");
    var offer=body.withObject("/discoveryUpdate/offer");
    offer.put("expiresAt","2026-12-30T10:20:00.12345Z");
    var u=CsvDiscoveryDelivery.parse(body);
    var query=u.query("t1");
    var assessment=reply.withObject("/assessment").put("expiresAt","2026-12-30T10:20:00.123450Z");
    var before=hash(body);
    var proof=hash(reply);
    assertThat(u.verify(query,reply,now).path("proofHash").asText()).isEqualTo(proof);
    assertThat(hash(reply)).isEqualTo(proof);
    assertThat(hash(body)).isEqualTo(before);
    assessment.put("expiresAt","2026-12-30T10:20:00.123451Z");
    assertThatThrownBy(()->u.verify(query,reply,now)).hasMessage("DISCOVERY_OFFER_INVALID");
  }

  @Test void onlyTransportOutagesAreSharedAndProofConflictsRemainDistinct() {
    assertThat(CsvDiscoveryEvidence.offline(new SourceApiFetchPort.Failure("SOURCE_UNAVAILABLE",null))).isTrue();
    for(int status:List.of(408,425,429,500,501,503,505,599)) {
      var pending=RowSemantic.serviceFailure(status,List.of("108000"));
      assertThat(CsvDiscoveryEvidence.offline(pending)).isFalse();
      assertThat(RowCsvPractice.retryDelay(pending)).isEqualTo(Duration.ofHours(30));
    }
    for(var reason:List.of("ASSESS_RECEIPT_EXPIRED","DISCOVERY_RELEASE_CHANGED")) {
      var failure=new SourceApiFetchPort.Failure("SOURCE_REQUEST_REJECTED",null,reason,null,null,409);
      assertThat(RowSemantic.proofFailure(failure)).hasMessage(reason);
    }
  }

  @Test void closedCommandsAndCompletionProof() {
    assertThatThrownBy(()->CsvDiscoveryDelivery.parse(body.deepCopy().put("basis","x"))).isInstanceOf(IllegalArgumentException.class);
    var update=body.withObject("/discoveryUpdate");
    update.withObject("/offer").put("label","x");
    assertThatThrownBy(()->CsvDiscoveryDelivery.parse(body)).isInstanceOf(IllegalArgumentException.class);
    body.set("discoveryUpdate",f.get("noMatch"));
    var u=CsvDiscoveryDelivery.parse(body);
    var query=u.query("t1");
    var result=JSON.createObjectNode().put("requestHash",hash(query)).put("complete",false);
    assertThatThrownBy(()->u.verify(query,result,now)).hasMessage("DISCOVERY_OFFER_INVALID");
    u.verify(query,result.put("complete",true),now);
    var decision=f.withObject("/decision");
    assertThatThrownBy(()->CsvDiscoveryDecision.parse(u.challenge(),JSON.writeValueAsBytes(decision.put("semanticId","x"))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(()->CsvDiscoveryDecision.parse(u.challenge(),("{\"action\":\"DISMISS\","+canonical(decision).substring(1)).getBytes()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test void incompatibleExpiredOrUnboundCannotBeInstalled() {
    var u=CsvDiscoveryDelivery.parse(body);
    var query=u.query("t1");
    var reply=proof(f,query);
    assertThatThrownBy(()->u.verify(query,reply,now.plusSeconds(1200))).hasMessage("ASSESS_RECEIPT_EXPIRED");
    for(String key:List.of("assessRef","verdict","bindingHash","expiresAt","published")) {
      var wrong=reply.deepCopy();
      wrong.withObject("/assessment").put(key,"INCOMPATIBLE");
      assertThatThrownBy(()->u.verify(query,wrong,now)).hasMessage("DISCOVERY_OFFER_INVALID");
    }
    assertThatThrownBy(()->u.verify(query.put("ordinal",0),reply,now)).hasMessage("DISCOVERY_OFFER_INVALID");
    reply.withArray("/assessment/evidence").removeAll();
    assertThatThrownBy(()->u.verify(query,reply,now)).hasMessage("DISCOVERY_OFFER_INVALID");
  }

  @Test void terminalDecisionsAndLateSequencesAreFenced() {
    var candidate=CsvDiscoveryOffers.State.CANDIDATE_AVAILABLE;
    for(var state:List.of("CANCELLED","TERM_REVIEW_REQUIRED","READY_FOR_REVISION","NO_MATCH","BLOCKED"))
      assertThatThrownBy(()->CsvDiscoveryOffers.State.valueOf(state).accept(candidate,4,5)).isInstanceOf(RuntimeException.class);
    assertThatThrownBy(()->CsvDiscoveryOffers.State.SEARCHING.accept(candidate,4,4)).isInstanceOf(RuntimeException.class);
    CsvDiscoveryOffers.State.RETRY_WAIT.accept(candidate,4,5);
    assertThatThrownBy(()->candidate.accept(CsvDiscoveryOffers.State.NO_MATCH,4,5)).isInstanceOf(RuntimeException.class);
  }

  @Test void browserDecisionsAndReceiptsMatchTheOwner() throws Exception {
    var u=CsvDiscoveryDelivery.parse(body);
    for (var pair:Map.of("dismiss","dismissed","cancel","cancelled","decision","ready").entrySet()) {
      var command=f.required(pair.getKey());
      assertThat(command.required("configurationHash")).isEqualTo(u.update().required("configurationHash"));
      var parsed=CsvDiscoveryDecision.parse(u.challenge(),JSON.writeValueAsBytes(command));
      var from=pair.getKey().equals("cancel")?CsvDiscoveryOffers.State.RETRY_WAIT:CsvDiscoveryOffers.State.CANDIDATE_AVAILABLE;
      var receipt=f.required(pair.getValue());
      var request=receipt.has("requestId")?UUID.fromString(receipt.get("requestId").asText()):null;
      assertThat(parsed.receipt(parsed.transition(from,true),request)).isEqualTo(receipt);
    }
  }

  @Test void cancellationDoesNotAcceptAnOfferOrAnAlternativeValue() throws Exception {
    var u=CsvDiscoveryDelivery.parse(body);
    var cmd=f.withObject("/decision").put("action","CANCEL_SEARCH");
    assertThatThrownBy(()->CsvDiscoveryDecision.parse(u.challenge(),JSON.writeValueAsBytes(cmd)))
        .isInstanceOf(IllegalArgumentException.class);
    cmd.remove("offerId");
    var cancel=CsvDiscoveryDecision.parse(u.challenge(),JSON.writeValueAsBytes(cmd));
    var state=cancel.transition(CsvDiscoveryOffers.State.RETRY_WAIT,false);
    assertThat(state).isEqualTo(CsvDiscoveryOffers.State.CANCELLED);
    assertThatThrownBy(()->cancel.transition(CsvDiscoveryOffers.State.CANDIDATE_AVAILABLE,false))
        .hasMessage("DISCOVERY_CARD_STALE");
    assertThatThrownBy(()->state.accept(CsvDiscoveryOffers.State.SEARCHING,2,3)).hasMessage("DISCOVERY_CARD_STALE");
    u.update().put("state","SEARCHING").put("reasonCode","SEARCHING").remove("offer");
    assertThat(CsvDiscoveryDelivery.parse(body).receipt(null,1).has("offerId")).isFalse();
    u.update().put("reasonCode","UNTRUSTED");
    assertThatThrownBy(()->CsvDiscoveryDelivery.parse(body)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test void publishedUsesActiveRevisionAndExactTargets() {
    ObjectNode published=f.withObject("/targets/columns/0").deepCopy().without("ordinal");
    published.set("publicationSetId",f.at("/targets/publicationSetId"));
    var columns=JSON.createArrayNode().addNull();
    columns.addObject().put("use","VALUE");
    var c=new RowCsvPractice.TermContext(UUID.randomUUID(),UUID.randomUUID(),7,2,"urn:root",
        hash(f.get("originBasis")).substring(7),"binding",columns,true);
    var p=CsvDiscoveryTargetBridge.plan(c,1,JSON.createObjectNode().set("published",published));
    p.set("targetRequestId",f.at("/targets/requestId"));
    p.set("publicationSetId",published.get("publicationSetId"));
    var remote=mock(RowCsvTermCommands.Gateway.class);
    var page=JSON.createObjectNode();
    page.putArray("missing");
    page.putArray("terms").add(published.put("status","ACTIVE").put("artifactType","PROPERTY"));
    when(remote.published(anyList())).thenReturn(page);
    RowCsvTermCommands.step(p,remote,ignored->fail());
    assertThat(p.get("meaningTargets")).isEqualTo(f.get("targets"));
    published.put("semanticVersion","2.0.0");
    assertThatThrownBy(()->RowCsvTermCommands.step(p,remote,ignored->fail())).isInstanceOf(IllegalArgumentException.class);
  }

  @Test void fifthOptionCannotDisplaceHumanChoice() throws Exception {
    var old=RowCsvMeaningsTest.offers(new RowCsvAccessTest().basis);
    var chosen=RowCsvMeaningsTest.command(old).get("columns");
    var next=old.deepCopy();
    var options=next.withArray("/columns/1/options").removeAll();
    for(int i=0;i<5;i++) {
      ObjectNode option=old.at("/columns/1/options/0").deepCopy();
      option.withObject("/leaf/target").put("propertyIri","urn:test:"+i);
      options.add(RowCsvMeaningsTest.sign(option));
    }
    assertThatThrownBy(()->CsvDiscoveryTargetBridge.protect(old,next,chosen)).hasMessage("DISCOVERY_SELECTION_CONFLICT");
    var targets=f.withObject("/targets");
    targets.withObject("/columns/0").put("semanticId","urn:test:0");
    // Before Discovery V2 ordinary targets checked the requested property and
    // left the alternatives unchanged (1b185846, RowCsvPractice.propose).
    var csv=mock(RowCsvPractice.class,CALLS_REAL_METHODS);
    var refs=JSON.createObjectNode().put("urn:test:0","PROPERTY:"+targets.at("/columns/0/revisionId").asText());
    var beforeRefs=JSON.createObjectNode();
    for(var iri:CsvMeaningCatalog.references(old.at("/columns/1/options/0"))) beforeRefs.put(iri,"PROPERTY:previous");
    var earlier=new CsvMeaningHistory.Plan(old,null,1,beforeRefs);
    var ordinary=new CsvMeaningHistory.Plan(next,null,1,refs);
    RowCsvPractice.checkTargets(targets,ordinary,targets,next.get("rowClassRef").asText());
    assertThat(csv.targetPlan(earlier,ordinary,targets,()->fail("no snapshot"),o->fail("no rewrite"))).isSameAs(ordinary);
    org.springframework.test.util.ReflectionTestUtils.setField(csv,"discoveryOffersEnabled",true);
    var fixed=CsvDiscoveryTargetBridge.reserve(old,next,chosen,targets);
    assertThatThrownBy(()->csv.targetPlan(earlier,ordinary,targets,()->chosen,o->{
      assertThat(o).isEqualTo(fixed);
      return new CsvMeaningHistory.Plan(o,null,1,refs);
    })).hasMessage("DISCOVERY_SELECTION_CONFLICT");
    CsvDiscoveryTargetBridge.protect(old,fixed,chosen);
    assertThat(RowCsvMeanings.carry(fixed,chosen,old)).isEqualTo(chosen);
    assertThat(fixed.at("/columns/1/options").size()).isEqualTo(5);
    assertThat(fixed.at("/columns/1/complete").asBoolean()).isFalse();
    assertThat(fixed.at("/columns/1/options/0")).isEqualTo(next.at("/columns/1/options/0"));
    assertThat(next.at("/columns/1/complete").asBoolean()).isTrue();
  }

  @Test void adoptionReconcilesPendingReceiptAfterProcessLoss() {
    var u=CsvDiscoveryDelivery.parse(body);
    var query=u.query("t1");
    var verified=u.verify(query,proof(f,query),now);
    var columns=JSON.createArrayNode().addNull();
    columns.addObject().put("use","VALUE");
    var c=new RowCsvPractice.TermContext(UUID.randomUUID(),u.challenge(),7,2,"urn:root",
        hash(f.get("originBasis")).substring(7),"binding",columns,true);
    var plan=CsvDiscoveryTargetBridge.plan(c,1,verified).put("maxItems",100);
    assertThat(plan.path("state").asText()).isEqualTo("PREPARING");
    var adopt=plan.withObject("/items/0/adopt");
    adopt.withObject("/Arguments").set("commandKey",f.at("/adoption/commandKey"));
    assertThat(adopt.get("Arguments")).isEqualTo(f.get("adoption"));
    assertThat(adopt.get("TableContext")).isEqualTo(f.get("adoptionContext"));
    var key=f.at("/adoption/commandKey").asText();
    var clock=Clock.fixed(now,ZoneOffset.UTC);
    var g=mock(RowCsvTermCommands.Gateway.class);
    var saved=new java.util.concurrent.atomic.AtomicReference<ObjectNode>();
    when(g.command("adopt",key,adopt)).thenThrow(new IllegalStateException("lost"));
    assertThatThrownBy(()->RowCsvTermCommands.step(plan,g,p->saved.set(p.deepCopy()),clock)).hasMessage("lost");
    ObjectNode draft=verified.deepCopy().retain("requestId","candidateId","semanticId","assessRef","bindingHash");
    var revision=UUID.randomUUID().toString();
    draft.put("status","DRAFT").put("revisionId",revision).put("origin","DISCOVERY").put("targetOrdinal",1)
        .put("artifactId",UUID.randomUUID().toString()).put("expectedRowVersion",1).put("semanticVersion","1.0.0");
    var receipt=JSON.createObjectNode().put("commandKey",key).put("operation","ADOPT").put("state","DRAFT")
        .put("revisionId",revision).put("rowVersion",1);
    receipt.set("result",draft);
    when(g.command(eq("read"),anyString(),any())).thenReturn(receipt);
    var restarted=parseFile(canonical(saved.get()));
    RowCsvTermCommands.step(restarted,g,ignored->fail(),Clock.fixed(now.plusSeconds(108000),ZoneOffset.UTC));
    verify(g,times(1)).command(eq("adopt"),anyString(),any());
    assertThat(restarted.at("/items/0/revisionId").textValue()).isEqualTo(revision);
    assertThat(restarted.has("pending")).isFalse();
    assertThat(restarted.has("meaningTargets")).isFalse();
  }
}
