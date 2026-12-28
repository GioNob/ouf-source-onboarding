package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RowV2ContractTest {
  private static final Path ROOT=Path.of("contracts","ouf.row-model.v2");

  static ObjectNode fixture(String name) throws Exception {
    return parse(Files.readAllBytes(ROOT.resolve(name+".json")));
  }
  /** The frozen examples come before the held rows. An API lot always declares them, even when there are none. */
  static ObjectNode withHeldRows(ObjectNode event) {
    boolean signed=event.path("outcomeHash").asText().equals(hash(event.deepCopy().without("outcomeHash")));
    var held=event.putObject("heldRows").put("contract","ouf.held-rows.v1").put("rows",0).put("withoutId",0).put("complete",true);
    held.putArray("ids");
    held.putArray("excludedIds");
    if (signed) sign(event);
    return event;
  }
  static void sign(ObjectNode event) {
    event.remove("outcomeHash");
    event.put("outcomeHash",hash(event));
  }
  static ObjectNode model(String name) throws Exception { return (ObjectNode)fixture("casi-riferimento/"+name).required("model"); }

  @BeforeAll static void verifyInventory() throws Exception {
    var inventory=fixture("impronte");
    assertThat(inventory.size()).isEqualTo(51);
    try (var files=Files.walk(ROOT)) {
      var paths=files.filter(f -> f.toString().endsWith(".json") && !f.endsWith("impronte.json")).toList();
      // Keep the historical inventory closed. Additional files must belong to csv-130.
      var extension=fixture("csv-130/impronte");
      var expected=new HashSet<String>();
      inventory.fieldNames().forEachRemaining(expected::add);
      extension.fieldNames().forEachRemaining(name->expected.add(name.endsWith(".schema.json")?name:"csv-130/"+name));
      assertThat(paths.stream().map(f->ROOT.relativize(f).toString().replace('\\','/')).toList())
          .containsExactlyInAnyOrderElementsOf(expected);
      for (var f:paths) {
        String key=ROOT.relativize(f).toString().replace('\\','/');
        if (!inventory.has(key)) continue;
        assertThat(hash(parse(Files.readAllBytes(f)))).as(key).isEqualTo(inventory.required(key).asText());
      }
    }
  }

  static MappingBundleCompiler.Publication pins(JsonNode b) {
    return new MappingBundleCompiler.Publication(b.get("scope"),b.path("onboardingVersionId").asText(),
        b.get("configurationHash").asText(),b.get("configRevision").longValue(),b.get("generation").asText(),
        b.at("/source/sourceSchemaRef").asText(),b.get("authorityPolicyRef").asText(),
        b.get("changeRepresentationProfile").asText(),b.get("projections"));
  }

  @Test void sameFrozenCandidateBothConsumersAndNoStaleProof() throws Exception {
    var b=fixture("esempi/bundle-attesa");
    var candidate=JSON.createObjectNode();
    candidate.set("mapping",b);
    var tenant=b.at("/scope/tenant").asText();
    var proofs=JSON.createArrayNode();
    for (String consumer:List.of("INGESTION_RUNTIME","UDP")) {
      var proof=proofs.addObject().put("consumer",consumer).put("attestationRef",UUID.randomUUID().toString())
          .put("compatible",true).put("expiresAt",java.time.Instant.now().plusSeconds(120).toString());
      for (String k:List.of("configurationHash","configRevision","bundleHash")) proof.set(k,b.required(k));
    }
    var transport=mock(RowControlGateway.class);
    var source=b.at("/scope/sourceId").asText();
    when(transport.check(tenant,source,"INGESTION_RUNTIME","CHECK",candidate))
        .thenReturn((ObjectNode)proofs.get(0));
    when(transport.check(tenant,source,"UDP","CHECK",candidate))
        .thenReturn((ObjectNode)proofs.get(1));
    var gateway=new RowGateway(Optional.of(transport));
    assertThat(gateway.attest(tenant,candidate)).isEqualTo(proofs);
    var together=new java.util.concurrent.CyclicBarrier(2);
    var ended=new java.util.concurrent.atomic.AtomicBoolean();
    var refused=new IllegalArgumentException("refused");
    var ingestion=mock(RowControlGateway.class);
    when(ingestion.check(tenant,source,"INGESTION_RUNTIME","CHECK",candidate)).thenAnswer(call->{
      together.await(20,java.util.concurrent.TimeUnit.SECONDS);
      if (ended.get()) return proofs.get(0);
      throw refused;
    });
    when(ingestion.check(tenant,source,"UDP","CHECK",candidate)).thenAnswer(call->{
      together.await(20,java.util.concurrent.TimeUnit.SECONDS);
      Thread.sleep(200);
      ended.set(true);
      return proofs.get(1);
    });
    // Each check meets the other one: asked one after the other they would never end. None outlives the request.
    assertThatThrownBy(()->new RowGateway(Optional.of(ingestion)).attest(tenant,candidate)).isSameAs(refused);
    assertThat(ended).isTrue();
    assertThat(new RowGateway(Optional.of(ingestion)).attest(tenant,candidate)).isEqualTo(proofs);
    for (String k:List.of("consumer","bundleHash","configurationHash","configRevision","compatible","attestationRef","expiresAt")) {
      var changed=proofs.deepCopy();
      var udp=(ObjectNode)changed.get(1);
      if ("consumer".equals(k) || "attestationRef".equals(k)) udp.set(k,proofs.get(0).get(k));
      else if ("expiresAt".equals(k)) udp.put(k,java.time.Instant.EPOCH.toString());
      else if ("compatible".equals(k)) udp.put(k,false);
      else udp.put(k,"changed");
      assertThatThrownBy(()->RowGateway.verify(changed,b)).as(k).hasMessage("ROW_COMPATIBILITY");
    }
    proofs.remove(1);
    assertThatThrownBy(()->RowGateway.verify(proofs,b)).hasMessage("ROW_COMPATIBILITY");
  }

  @Test void orderedProjectionAndCsvExclusion() throws Exception {
    var api=model("attesa");
    var flat=JSON.createArrayNode().add("sigla").add("tono").add("codice").add("nome");
    assertThat(canonical(RowPublication.projection(api,flat))).isEqualTo("[\"/sigla\",\"/tono\",\"/codice\",\"/nome\"]");
    var props=(ObjectNode)api.at("/source/projection/document/properties");
    props.set("a/b~c",props.remove("tono"));
    ((ObjectNode)api.at("/plan/leaves/1")).put("field","/a~1b~0c");
    flat.set(1,TextNode.valueOf("a/b~c"));
    assertThat(RowPublication.projection(api,flat).get(1).asText()).isEqualTo("/a~1b~0c");
    flat.add("/sigla");
    assertThatThrownBy(()->RowPublication.projection(api,flat)).hasMessage("MODEL_PROJECTION");
    var csv=model("esclusione");
    var names=JSON.createArrayNode().add("sigla").add("titolo");
    assertThat(RowPublication.projection(csv,names)).isEqualTo(names);
    names.add("collaudo");
    assertThatThrownBy(()->RowPublication.projection(csv,names)).hasMessage("MODEL_PROJECTION");
  }

  @Test void pageShrinksWithoutSkippingRows() throws Exception {
    var csv=model("esclusione");
    var columns=RowCsvFiles.columns(csv,fixture("casi-riferimento/esclusione").at("/input/csv").asText().getBytes(StandardCharsets.UTF_8));
    var title=(ArrayNode)columns.get("titolo");
    title.set(0,TextNode.valueOf("a".repeat(MAX_BYTES/2)));
    title.set(1,TextNode.valueOf("b".repeat(MAX_BYTES/2)));
    var h=hash(csv.required("source"));
    var page=RowCsv.page(csv,columns,h,0,512);
    assertThat(page.required("nextOffset").asInt()).isOne();
    assertThat(RowCsv.page(csv,columns,h,1,512).at("/columns/titolo/0")).isEqualTo(title.get(1));
    title.set(0,TextNode.valueOf("a".repeat(MAX_BYTES)));
    assertThatThrownBy(()->RowCsv.page(csv,columns,h,0,512)).hasMessage("ROW_SIZE");
  }

  @Test void pairNeedsClosedEvidenceAndCountsCodesSeparately() throws Exception {
    var m=model("prima");
    var leaf=(ObjectNode)m.at("/plan/leaves/1");
    leaf.putArray("dependsOn").add("/nome");
    ((ObjectNode)leaf.get("codelist")).put("criterion","PAIR").put("descriptionField","/nome");
    ((ObjectNode)m.at("/source/projection/document/properties/nome")).putArray("enum").add("Blu").add("Rosso");
    var release=new RowSemantic.Release(m.get("catalog"),TextNode.valueOf("synthetic:release"));
    var semantic=mock(RowSemantic.class);
    assertThatThrownBy(()->RowCodelist.verifyDraft(m,JSON.createObjectNode(),release,null,semantic)).hasMessage("PAIR_EVIDENCE");
    verifyNoInteractions(semantic);
    var rule=JSON.createObjectNode();
    var proof=rule.putObject("pairRelations").putObject("/tono").put("authorized",true)
        .put("ref","synthetic:pairs").put("profileHash",hash(m.get("source"))).put("field","/tono");
    ((ObjectNode)m.at("/evidence/0")).put("kind","ATTESTED").put("ref","synthetic:pairs");
    proof.set("generation",release.generation());
    proof.set("catalog",m.get("catalog"));
    proof.set("valueMapRef",leaf.get("valueMapRef"));
    for (String key:List.of("sourceId","unitProfileRef")) proof.set(key,m.get("source").get(key));
    var c=leaf.get("codelist");
    for (String key:List.of("descriptionField","evidenceRef","propertyIri","period","rangeIri","branch","level","edition","sentinels"))
      proof.set(key,c.required(key));
    var pairs=proof.putArray("values");
    pairs.addObject().put("code","B").put("description","Blu");
    pairs.addObject().put("code","R").put("description","Rosso");
    proof.put("pairsHash",hash(pairs));
    var accepted=JSON.createObjectNode();
    for (String key:List.of("matched","unmatched","ambiguous","rejected","assessmentRef")) accepted.set(key,c.required(key));
    var candidate=accepted.putObject("candidate");
    candidate.set("codelist",c);
    candidate.set("valueMap",m.at("/plan/valueMaps/0"));
    when(semantic.codelist(eq(m.get("tenant").asText()),any())).thenReturn(accepted);
    RowCodelist.verifyDraft(m,rule,release,null,semantic);
    var export=RowCodelist.pairEvidence(m,rule,leaf,release.generation());
    assertThat(export.get("ref").asText()).isEqualTo("synthetic:pairs");
    assertThat(export.get("evidenceRef")).isEqualTo(c.get("evidenceRef"));
    assertThat(export.get("values")).isEqualTo(pairs);
    assertThat(export.get("generation")).isEqualTo(release.generation());
    Files.writeString(Path.of("target","row-pair.json"),canonical(export),StandardCharsets.UTF_8);
    assertThatThrownBy(()->RowCodelist.pairEvidence(m,JSON.createObjectNode(),leaf,release.generation()))
        .hasMessage("PAIR_EVIDENCE");
    for (String key:List.of("sourceId","pairsHash","generation","profileHash","ref","valueMapRef")) {
      var changed=rule.deepCopy();
      ((ObjectNode)changed.at("/pairRelations/~1tono")).put(key,"changed");
      assertThatThrownBy(()->RowCodelist.verifyDraft(m,changed,release,null,semantic)).hasMessage("PAIR_EVIDENCE");
    }
    verify(semantic,times(1)).codelist(anyString(),any());
    var values=JSON.createArrayNode();
    values.addObject().put("code","Z").put("description","Blu").put("count",1);
    values.addObject().put("code","Z").put("description","Verde").put("count",2);
    var b=fixture("esempi/bundle-attesa");
    var req=RowCodelist.request(b,leaf,fixture("esempi/esito").at("/reviews/0"),values);
    assertThat(req.size()).isEqualTo(10);
    var codes=RowCodelist.population(values,true,true);
    assertThat(codes.size()).isOne();
    var result=JSON.createObjectNode().put("assessmentRef","synthetic:pair").put("matched",0)
        .put("unmatched",1).put("ambiguous",1).putNull("candidate");
    result.putArray("rejected");
    RowCodelist.validate(result,req,codes);
    result.put("ambiguous",0);
    assertThatThrownBy(()->RowCodelist.validate(result,req,codes)).hasMessage("CODELIST_COVERAGE");
  }

  @Test void protectedDistinctLookupForwardsOnlyResolvedValues() throws Exception {
    var b=fixture("esempi/bundle-attesa");
    var event=fixture("esempi/esito");
    var tenant=b.at("/scope/tenant").asText();
    var actor=new it.comune.trieste.ouf.authorization.PrincipalContext("reader",tenant,
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN,null,"acr","issuer","audience",Set.of(RowExchange.READ));
    var transport=mock(RowSemantic.class);
    var routes=mock(RowControlGateway.class);
    var gateway=new RowGateway(Optional.of(routes));
    when(transport.catalog(tenant)).thenReturn(new RowSemantic.Release(b.at("/model/catalog"),b.required("generation")));
    var reply=JSON.createObjectNode();
    for (String key:List.of("field","distinctRef","distinctHash")) reply.set(key,event.at("/reviews/0").required(key));
    reply.putArray("values").addObject().put("code","Z").put("count",1);
    when(routes.check(eq(tenant),eq(event.at("/lot/scope/sourceId").asText()),eq("INGESTION_RUNTIME"),
        eq("DISTINCT"),any())).thenAnswer(call->{
          ObjectNode request=call.getArgument(4);
          assertThat(request.size()).isEqualTo(7);
          assertThat(request.get("lot")).isEqualTo(event.get("lot"));
          assertThat(request.get("outcomeHash")).isEqualTo(event.get("outcomeHash"));
          assertThat(request.path("field").asText()).isEqualTo("/tono");
          assertThat(canonical(request)).doesNotContain("originalRef","lineageId");
          return reply;
        });
    when(transport.codelist(eq(tenant),any())).thenAnswer(call->{
      ObjectNode request=call.getArgument(1);
      assertThat(request.size()).isEqualTo(10);
      assertThat(request.get("values")).isEqualTo(reply.get("values"));
      var response=JSON.createObjectNode().put("assessmentRef","synthetic:review").put("matched",0)
          .put("unmatched",1).put("ambiguous",0).putNull("candidate");
      response.putArray("rejected");
      return response;
    });
    assertThat(RowCodelist.proposals(actor,event,b,gateway,transport).size()).isOne();
    ((ObjectNode)reply.at("/values/0")).put("count",2);
    assertThatThrownBy(()->RowCodelist.proposals(actor,event,b,gateway,transport)).hasMessage("CODELIST_COVERAGE");
    reply.put("distinctRef","different");
    assertThatThrownBy(()->RowCodelist.proposals(actor,event,b,gateway,transport)).hasMessage("VALUE_EVIDENCE_MISSING");
    verify(transport,times(1)).codelist(eq(tenant),any());
  }

  @Test void suspendedCommandHasNoLinkOrModel() {
    var service=new RowModelService(null,null,null,null,null,null,true,java.time.Duration.ofMinutes(1),"");
    service.v2Enabled=true;
    var material=JSON.createObjectNode().put("contract",RowV2.CONTRACT).put("state","DA_RIVEDERE");
    material.set("contracts",JSON.valueToTree(RowV2.CONTRACTS));
    material.putObject("source");
    var event=new RowModelArchive.Event(2,UUID.randomUUID(),java.time.Instant.now(),"digest",material,"service","context");
    var scope=new RowModelArchive.Scope(UUID.randomUUID(),UUID.randomUUID());
    var receipt=service.commandReceipt(scope,event);
    assertThat(receipt).containsOnlyKeys("practiceRef","version","state","next");
    JsonNode json=JSON.valueToTree(receipt);
    assertThat(json.at("/next/action").asText()).isEqualTo("BLOCKED");
    assertThat(json.at("/next/actor").asText()).isEqualTo("OPERATOR");
    assertThat(canonical(json)).doesNotContain("reviewUrl","verifiedReceiptRef");
    service.v2Enabled=false;
    assertThatThrownBy(()->service.commandReceipt(scope,event)).isInstanceOf(SecurityException.class);
  }

  @Test void allModelsAndNegativeExamples() throws Exception {
    var catalog=fixture("catalogo");
    for (String name:List.of("array","array-errore","csv","csv-errore","prima","rettifica","attesa","liste","decimali","esclusione"))
      RowModel.validate(model(name),catalog);
    for (String name:List.of("composizione","numero")) RowModel.validate(fixture("esempi/"+name),catalog);
    var reasons=fixture("esempi/motivi");
    for (var keys=reasons.fieldNames();keys.hasNext();) {
      String file=keys.next();
      var invalid=fixture("esempi/"+file.replace(".json",""));
      var base=reasons.get(file).get("base").asText();
      assertThatThrownBy(() -> {
        if (base.startsWith("bundle-")) MappingBundleCompiler.verify(invalid,model(base.substring(7)),catalog,
            pins(fixture("esempi/"+base)));
        else if (base.startsWith("esito")) LotOutcome.validate(withHeldRows(invalid),fixture("esempi/bundle-attesa"));
        else RowModel.validate(invalid,catalog);
      }).as(file).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @ParameterizedTest @ValueSource(strings={"attesa","esclusione","liste","decimali"})
  void exactBundle(String name) throws Exception {
    var expected=fixture("esempi/bundle-"+name);
    var m=model(name);
    var actual=MappingBundleCompiler.compile(m,fixture("catalogo"),pins(expected));
    assertThat(actual).isEqualTo(expected);
    ((ObjectNode)m.at("/plan/leaves/0")).put("accessReason","");
    assertThat(actual).isEqualTo(expected);
    assertThatThrownBy(() -> MappingBundleCompiler.compile(m,fixture("catalogo"),pins(expected)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest @ValueSource(strings={"esito","esito-bloccato","esito-list_changed","esito-list_missing"})
  void lot(String name) throws Exception {
    var event=withHeldRows(fixture("esempi/"+name));
    var b=fixture("esempi/bundle-attesa");
    LotOutcome.validate(event,b);
    String key=LotOutcome.key(event.get("lot"));
    ((ObjectNode)event.get("lot")).put("revision",999);
    assertThat(LotOutcome.key(event.get("lot"))).isEqualTo(key);
    event.remove("outcomeHash");
    event.put("outcomeHash",hash(event));
    assertThatThrownBy(() -> LotOutcome.validate(event,b)).hasMessage("LOT_BINDING");
  }

  @Test void fileEvidenceIsAlignedAndExcludesRejectedFields() throws Exception {
    var m=model("esclusione");
    var bytes=fixture("casi-riferimento/esclusione").at("/input/csv").asText().getBytes(StandardCharsets.UTF_8);
    var columns=RowCsvFiles.columns(m,bytes);
    assertThat(columns.has("collaudo")).isFalse();
    String h=hash(m.get("source"));
    var first=RowCsv.page(m,columns,h,0,1);
    assertThat(first.at("/columns/sigla/0").asText()).isEqualTo("M01");
    assertThat(first.get("nextOffset").asInt()).isOne();
    var last=RowCsv.page(m,columns,h,1,1);
    assertThat(last.at("/columns/titolo/0").asText()).isEqualTo("Ombra");
    assertThat(last.get("nextOffset").isNull()).isTrue();
    assertThatThrownBy(() -> RowCsvFiles.columns(model("prima"),bytes)).hasMessage("VALUE_EVIDENCE_MISSING");
    bytes[0]++;
    assertThatThrownBy(() -> RowCsvFiles.columns(m,bytes)).hasMessage("CSV_HASH");
  }

  @Test void sharedIntentUnknownAndExactNumbers() throws Exception {
    var input=fixture("intento");
    assertThat(RowIntent.original("PROPOSE",input.get("propose"))).isEqualTo(RowIntent.query(input.get("reconcile")));
    var first=model("prima");
    var change=(ObjectNode)model("rettifica").at("/plan/change");
    change.put("kind","UNKNOWN");
    var next=RowDraft.correct(first,0,"Non è noto",UUID.randomUUID(),change);
    assertThat(next.at("/plan/leaves")).isEqualTo(first.at("/plan/leaves"));
    assertThat(next.at("/plan/change/recheck")).isEqualTo(change.get("recheck"));
    var token=DecimalNode.valueOf(new java.math.BigDecimal("0.100000000000000001"));
    assertThat(RowDecimal.exact(token).path("decimal").asText()).isEqualTo("0.100000000000000001");
    assertThatThrownBy(() -> RowDecimal.exact(DoubleNode.valueOf(0.1))).hasMessage("DECIMAL_TYPE");
  }

  @Test void onlyAuthorizedDistinctsAreForwarded() throws Exception {
    var b=fixture("esempi/bundle-attesa");
    var event=fixture("esempi/esito");
    var review=event.at("/reviews/0");
    var leaf=b.at("/include/1");
    var values=JSON.createArrayNode();
    values.addObject().put("code","Z").put("count",1);
    var request=RowCodelist.request(b,leaf,review,values);
    assertThat(request.size()).isEqualTo(10);
    assertThat(request.get("values")).isEqualTo(values);
    assertThat(canonical(request)).doesNotContain("originalRef","lineageId","distinctRef","ingestionRunId");
    ((ObjectNode)values.get(0)).put("code","untested");
    assertThatThrownBy(() -> RowCodelist.request(b,leaf,review,values)).hasMessage("VALUE_EVIDENCE_MISSING");
    var semantic=mock(RowSemantic.class);
    assertThat(RowCodelist.proposals(null,event,b,null,semantic).size()).isZero();
    verifyNoInteractions(semantic);
  }

  @Test void disabledAndMissingClientFailBeforeIo() {
    var sources=mock(SourceApiService.class);
    var semantic=mock(RowSemantic.class);
    var service=new RowModelService(null,sources,null,null,semantic,null,true,java.time.Duration.ofMinutes(1),"");
    assertThatThrownBy(() -> service.evidence(null,null,1,"",0,1)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> service.reconcile(null,null)).isInstanceOf(SecurityException.class);
    verifyNoInteractions(sources,semantic);
  }
}
