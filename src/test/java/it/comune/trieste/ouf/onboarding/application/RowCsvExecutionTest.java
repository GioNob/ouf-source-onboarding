package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.util.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

class RowCsvExecutionTest {
  private static String id(int n) { return "10000000-0000-4000-8000-"+String.format(java.util.Locale.ROOT,"%012d",n); }
  private static ObjectNode produce() throws Exception { return produce(null); }

  private static ObjectNode produce(String label) throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var pin=v.get("pin");
    var now=java.time.Instant.parse("2026-01-15T09:00:00Z");
    ObjectNode model=v.at("/rounds/1/callback/model").deepCopy();
    if(label!=null) {
      String source="csv-"+UUID.randomUUID();
      String raw="sigla;titolo\nM01;"+label+"\nM02;Ombra\n";
      v.put("csv",raw);
      ((ObjectNode)pin).put("practiceRef",UUID.randomUUID().toString()).put("sourceId",source);
      ((ObjectNode)pin.get("unitProfileRef")).put("profileId",UUID.randomUUID().toString());
      var projected=RowCsv.source(source,pin.get("unitProfileRef"),"prisma-projection-1",";",
          raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      model.set("source",projected);
      ((ObjectNode)model.get("result")).set("binding",RowModel.binding(model));
      ((ObjectNode)pin).put("profileHash",hash(projected)).set("fileHash",projected.at("/observed/fileHash"));
    }
    var terms=new RowCsvTerms(model,pin).configuration((ObjectNode)v.get("terms"));
    var cfg=JSON.createObjectNode();
    cfg.set("batchId",v.at("/rounds/1/proposal/batchId"));
    cfg.set("receiptRef",v.at("/rounds/1/receipt/receiptRef"));
    cfg.set("model",model);
    cfg.set("pin",pin);
    cfg.set("configuration",terms);
    java.util.function.IntFunction<String> identifier=n->id(label==null?n:n+("Luna".equals(label)?200:400));
    var approved=new RowCsvCompiler.Approval(UUID.fromString(pin.get("practiceRef").asText()),UUID.fromString(identifier.apply(120)),
        UUID.fromString(identifier.apply(121)),hash(cfg),8,model,(ObjectNode)v.at("/rounds/1/callback/manifest"),terms,
        pin.get("generation").asText(),"staging://fixture/"+(label==null?"approved":label),now,"test","policy:fixture");
    var check=RowCsvCompiler.compile(new PublishedBundleCompiler(new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(JSON)),
        approved,v.get("csv").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var p=RowCsvGrant.preflight(check,new RowPeriodicGrant.Profile("client-o",hash(JSON.valueToTree("gateway")),
        RowCsvGrant.CONTENT,now.plusSeconds(3600)),now);
    var archive=check.deepCopy();
    var proofs=((ObjectNode)archive.get("evidence")).putArray("attestations");
    for(String name:List.of("INGESTION_RUNTIME","UDP")) {
      var proof=proofs.addObject().put("consumer",name).put("compatible",true)
          .put("attestationRef",name.equals("UDP")?identifier.apply(122):"ingestion:"+hash(check).substring(7))
          .put("expiresAt",now.plusSeconds(3600).toString());
      for(String k:List.of("configurationHash","configRevision","bundleHash")) proof.set(k,check.get("mapping").get(k));
    }
    var out=JSON.createObjectNode();
    out.set("check",check);
    out.set("preflight",p);
    out.set("install",RowLotCommands.install(UUID.fromString(identifier.apply(123)),archive,check.get("asset")));
    var request=out.putObject("request").put("publicationId",identifier.apply(124));
    var lot=request.putObject("lot").put("revision",model.get("revision").asInt()).put("partitionKey","part-0")
        .put("lotId",identifier.apply(125)).put("ingestionRunId",identifier.apply(126)).put("sequenceNo",1).putNull("baseVisibleHash");
    for(String k:List.of("scope","bundleHash")) lot.set(k,p.get(k));
    request.put("commandHash",hash(RowPeriodicGrant.command(lot)));
    var base=RowCsvGrant.headQuery(lot).put("sequenceNo",0);
    for(String k:List.of("lotId","ingestionRunId","visibleHash","outcomeHash")) base.putNull(k);
    request.set("base",base);
    var history=new ArrayList<RowPeriodicControl.Event>();
    var ref=p.at("/scope/bundleRef").asText();
    for(String owner:List.of("ONBOARDING","AUTHORIZATION")) {
      boolean o=owner.equals("ONBOARDING");
      var wire=JSON.createObjectNode().put("eventId",identifier.apply(o?124:127)).put("producer",owner)
          .put("version",approved.practice().toString()).put("operation",o?"PUBLISH":"MAPPING_READ")
          .put("scope",o?"PUBLISH:"+ref:canonical(JSON.createArrayNode().add("MAPPING_READ").add(ref).add("client-i")))
          .put("sequence",1).put("authorityVersion",8).put("decisionRef",identifier.apply(o?121:128)).put("allowed",true)
          .put("configRevision",8).put("withdrawalHead",0).put("effectiveAt",now.toString()).put("freshUntil",now.plusSeconds(3600).toString());
      for(String k:List.of("tenant","sourceId","bundleRef")) wire.set(k,p.get("scope").get(k));
      history.add(new RowPeriodicControl.Event(wire,true));
      out.putObject(owner).set("event",wire);
    }
    var events=RowPeriodicControl.events(p,check.get("mapping"),"client-i",
        new RowPeriodicControl.History(0L,false,List.of(history.getFirst()),List.of(history.getLast())),now);
    var pair=RowCsvGrant.pair(p,request,check,proofs,events,now.plusSeconds(3600),now);
    out.set("pair",pair);
    for(String owner:List.of("ONBOARDING","AUTHORIZATION")) {
      var proof=(ObjectNode)out.get(owner);
      var query=RowCsvGrant.installedQuery(p,proofs);
      proof.set("installedQuery",query);
      proof.set("installed",query.deepCopy().put("state","INSTALLED"));
      proof.set("headQuery",RowCsvGrant.headQuery(lot));
      proof.set("head",base);
      proof.set("answer",RowIngestionDecision.response((ObjectNode)pair.get("grant"),owner,true));
    }
    return out;
  }

  @Test void compiledRelationIsRestrictedEvenForAnOpenProperty() throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var model=(ObjectNode)v.at("/rounds/1/callback/model");
    RowCsvAccessTest.restrict(model);
    ((ObjectNode)model.at("/plan/leaves/1")).put("dataAccessLabel","OPEN").put("accessReason",RowV2.OPEN_REASON);
    ((ObjectNode)model.at("/plan/leaves/1/target")).put("node","detail");
    var node=((ObjectNode)model.get("plan")).withArray("nodes").addObject()
        .put("id","detail").put("parent","record").put("portion","").put("reason","Dettaglio");
    node.putArray("evidenceRefs").add("file");
    node.putArray("path").addObject().put("propertyIri","urn:link").put("direction","FORWARD")
        .put("classIri",model.at("/plan/roots/record").asText()).put("optionalKey",false).putArray("key");
    ((ObjectNode)v.at("/terms/terms/3")).put("semanticId","urn:link").put("artifactType","RELATIONSHIP");
    ((ObjectNode)model.get("result")).set("binding",RowModel.binding(model));
    var check=compile(v,v.get("csv").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var edge=(ObjectNode)check.at("/publication/dataAccessPolicies/2");
    assertThat(edge.path("scope").asText()).isEqualTo("RELATIONSHIP");
    assertThat(edge.path("target").asText()).isEqualTo("urn:link");
    assertThat(edge.path("label").asText()).isEqualTo("RESTRICTED");
    edge.put("label","OPEN");
    assertThatThrownBy(()->RowPublication.executionPins(check.get("publication"),check.get("mapping"),
        v.at("/rounds/1/callback/manifest"))).hasMessage("ROW_EXECUTION_PINS");
  }

  @Test void accessIsBoundToEachProperty() throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var model=(ObjectNode)v.at("/rounds/1/callback/model");
    RowCsvAccessTest.restrict(model);
    ((ObjectNode)model.at("/plan/leaves/1")).put("dataAccessLabel","OPEN").put("accessReason","Apertura esplicita in THS.");
    ((ObjectNode)model.get("result")).set("binding",RowModel.binding(model));
    ((com.fasterxml.jackson.databind.node.ArrayNode)v.at("/terms/terms")).remove(3);
    var candidate=compile(v,v.get("csv").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var publication=candidate.get("publication");
    var policies=publication.path("dataAccessPolicies");
    assertThat(policies.size()).isEqualTo(2);
    assertThat(policies.at("/0/label").asText()).isEqualTo("RESTRICTED");
    assertThat(policies.at("/1/label").asText()).isEqualTo("OPEN");
    var mapping=(ObjectNode)candidate.get("mapping");
    var manifest=v.at("/rounds/1/callback/manifest");
    var links=(com.fasterxml.jackson.databind.node.ArrayNode)policies;
    links.add(((ObjectNode)policies.get(0)).deepCopy());
    assertThatThrownBy(()->RowPublication.executionPins(publication,mapping,manifest)).hasMessage("ROW_EXECUTION_PINS");
    links.remove(2);
    RowPublication.executionPins(publication,mapping,manifest);
    ((ObjectNode)policies.get(0)).put("label","OPEN");
    ((ObjectNode)policies.get(1)).put("label","RESTRICTED");
    assertThatThrownBy(()->RowPublication.executionPins(publication,candidate.get("mapping"),v.at("/rounds/1/callback/manifest")))
        .hasMessage("ROW_EXECUTION_PINS");
  }

  private static ObjectNode compile(ObjectNode v,byte[] raw) {
    var pin=v.get("pin");
    ObjectNode model=(ObjectNode)v.at("/rounds/1/callback/model");
    var terms=new RowCsvTerms(model,pin).configuration((ObjectNode)v.get("terms"));
    var approval=new RowCsvCompiler.Approval(UUID.fromString(pin.get("practiceRef").asText()),UUID.fromString(id(120)),
        UUID.fromString(id(121)),hash(model),8,model,(ObjectNode)v.at("/rounds/1/callback/manifest"),terms,
        pin.get("generation").asText(),"staging://fixture/approved",java.time.Instant.now(),"test","policy:fixture");
    return RowCsvCompiler.compile(new PublishedBundleCompiler(new it.comune.trieste.ouf.onboarding.domain.CanonicalHash(JSON)),
        approval,raw);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"TEXT_JOIN_V1","POINT_FROM_LAT_LON_V1"})
  void constructorInputsAndNativeTypes(String kind) throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var model=(ObjectNode)v.at("/rounds/1/callback/model");
    var leaf=(ObjectNode)model.at("/plan/leaves/1");
    leaf.putArray("dependsOn").add("sigla");
    boolean point=kind.startsWith("POINT");
    var spec=leaf.putObject("constructor").put("constructorId",kind);
    var params=spec.putObject("params");
    if(!point) params.put("separator"," / ");
    var inputs=spec.putArray("inputs");
    inputs.addObject().put("role",point?"lat":"part").put("fieldName","titolo").put("reader",point?"DECIMAL_COMMA_V1":"TEXT_NFC_TRIM_V1");
    inputs.addObject().put("role",point?"lon":"part").put("fieldName","sigla").put("reader",point?"DECIMAL_DOT_V1":"IDENTITY");
    ((ObjectNode)model.get("result")).set("binding",RowModel.binding(model));
    var check=compile(v,v.get("csv").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    assertThat(check.at("/mapping/include/1/constructor")).isEqualTo(spec);
    var udp=check.at("/publication/extractionProfile/runtime/udp");
    assertThat(udp.at("/materialization/properties/1/datatype").asText()).isEqualTo(point?"geometry":"string");
    if(point) {
      assertThat(udp.at("/spatial/geometry/sourceField")).isEqualTo(leaf.at("/target/propertyIri"));
      assertThat(udp.at("/spatial/geometry/canonicalSrid").intValue()).isEqualTo(4326);
      assertThat(udp.at("/spatial/geometry/crsPolicy/sourceAxisOrder").asText()).isEqualTo("XY");
      RowCsvAccessTest.restrict(model);
      ((com.fasterxml.jackson.databind.node.ArrayNode)v.at("/terms/terms")).remove(3);
      ((ObjectNode)model.get("result")).set("binding",RowModel.binding(model));
      var restricted=compile(v,v.get("csv").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8));
      var geometry=(ObjectNode)restricted.at("/publication/extractionProfile/runtime/udp/spatial/geometry");
      assertThat(geometry.path("accessLabel").asText()).isEqualTo("RESTRICTED");
      geometry.put("accessLabel","OPEN");
      assertThatThrownBy(()->RowPublication.executionPins(restricted.get("publication"),restricted.get("mapping"),
          v.at("/rounds/1/callback/manifest"))).hasMessage("ROW_EXECUTION_PINS");
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
  void metadataUsesTheFixedDatasetAndAnOrdinaryProperty(boolean controlled) throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var model=(ObjectNode)v.at("/rounds/1/callback/model");
    if (controlled) RowCsvAccessTest.restrict(model);
    else ((ObjectNode)model.at("/plan/roots")).put("dataset",RowV2.DATASET);
    ((ObjectNode)model.at("/plan/leaves/1/target")).put("node","dataset").put("role","METADATA");
    ((com.fasterxml.jackson.databind.node.ArrayNode)v.at("/terms/terms")).remove(3);
    ((ObjectNode)model.get("result")).set("binding",RowModel.binding(model));
    var check=compile(v,v.get("csv").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    assertThat(check.at("/mapping/projections").size()).isEqualTo(2);
    assertThat(check.at("/mapping/include/1/dataAccessLabel").asText()).isEqualTo(controlled?"RESTRICTED":"OPEN");
  }

  @Test void installTooLargeEvenWhenCheckFits() throws Exception {
    var v=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    var model=(ObjectNode)v.at("/rounds/1/callback/model");
    var source=model.get("source");
    String sep=source.at("/projection/delimiter").asText();
    var csv=new StringBuilder("sigla"+sep+"titolo\n");
    for(int i=0;i<10000;i++) csv.append(i).append(sep).append("ok\n");
    var raw=csv.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    model.set("source",RowCsv.source(source.get("sourceId").asText(),source.get("unitProfileRef"),
        source.get("schemaVersion").asText(),sep,raw));
    ((ObjectNode)model.at("/plan/groups/0")).put("id","g".repeat(34));
    ((ObjectNode)model.get("result")).set("binding",RowModel.binding(model));
    assertThatThrownBy(()->compile(v,raw)).hasMessage("CSV_INSTALL_SIZE");
  }

  @Test void attestationBytesCountAtTheBoundaryAndCheckRemainsBare() throws Exception {
    var v=produce();
    var check=(ObjectNode)v.get("check");
    var install=(ObjectNode)v.get("install");
    var proofs=install.at("/candidate/evidence/attestations");
    ((ObjectNode)proofs.get(1)).put("expiresAt","2030-01-01T12:00:00.123456Z");
    ((ObjectNode)install.at("/candidate/publication")).put("padding","");
    int remaining=MAX_BYTES-canonical(install).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    var padding="è".repeat(remaining/2)+"x".repeat(remaining%2);
    var pub=(ObjectNode)check.get("publication");
    pub.put("padding",padding);
    RowCsvCompiler.measure(check);
    assertThat(check.get("evidence").has("attestations")).isFalse();
    pub.put("padding",padding+"x");
    assertThatThrownBy(()->RowCsvCompiler.measure(check)).hasMessage("CSV_INSTALL_SIZE");
    pub.put("padding","è".repeat(MAX_BYTES/2));
    assertThatThrownBy(()->RowCsvCompiler.measure(check)).hasMessage("CSV_CHECK_SIZE");
  }

  @Test void preflightAlsoHasToFitBeforeReview() throws Exception {
    var check=(ObjectNode)produce().get("check");
    var now=java.time.Instant.parse("2026-01-15T09:00:00Z");
    var tooLarge=new RowPeriodicGrant.Profile("c".repeat(65536),hash(check),RowCsvGrant.CONTENT,now.plusSeconds(60));
    assertThatThrownBy(()->RowCsvGrant.preflight(check,tooLarge,now)).hasMessage("CSV_PREFLIGHT_SIZE");
  }

  @Test void foreignOrPartialCommandsFail() throws Exception {
    ObjectNode request=produce().get("request").deepCopy();
    for(String k:List.of("base","lot","commandHash","publicationId")) {
      var broken=request.deepCopy();
      broken.remove(k);
      assertThatThrownBy(()->RowCsvGrant.validate(broken)).isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(()->RowCsvGrant.validate(request.deepCopy().put("other",1))).isInstanceOf(IllegalArgumentException.class);
    ((ObjectNode)request.get("base")).put("visibleHash",hash(request));
    assertThatThrownBy(()->RowCsvGrant.validate(request)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test void actualPublicationAndBothOwners() throws Exception {
    var path=Path.of("contracts/row-qualification/csv-execution.json");
    var actual=canonical(produce());
    if(Boolean.getBoolean("writeCsvVector")) Files.writeString(path,actual+"\n");
    var v=parse(Files.readAllBytes(path));
    assertThat(canonical(v)).isEqualTo(actual);
    assertThat(v.at("/preflight").size()).isEqualTo(14);
    assertThat(hash(v.get("check"))).isEqualTo(v.at("/preflight/candidateHash").asText());
    assertThat(v.at("/check/asset").size()).isEqualTo(4);
    assertThat(v.at("/install/candidate/asset")).isEqualTo(v.at("/install/asset"));
    assertThat(v.at("/pair/grant").size()).isEqualTo(26);
    for(String owner:java.util.List.of("ONBOARDING","AUTHORIZATION")) {
      assertThat(v.at("/"+owner+"/answer/grantHash").asText()).isEqualTo(hash(v.at("/pair/grant")));
      assertThat(v.at("/"+owner+"/installed/state").asText()).isEqualTo("INSTALLED");
    }
  }

  @Test void noClaimsWithoutReceiptOrMatchingHead() {
    var out=new java.util.HashMap<String,Object>();
    RowCsvExecution.describe(out,"APPROVED",null,null);
    assertThat(out).containsKeys("message","next").doesNotContainKeys("represented","publicationRef","canonicalType");
    assertThatThrownBy(()->RowCsvExecution.describe(out,"VISIBLE",null,null)).isInstanceOf(RuntimeException.class);
  }

  @Test void routesUseRoleAndOperationForNewCsvOnly() {
    var k=new RowControlGateway.Key("t","new","AUTHORIZATION","UDP","HEAD");
    assertThat(RowControlGateway.csvKey(k).source()).isEqualTo("$CSV");
    assertThat(RowControlGateway.csvKey(k).producer()).isEqualTo("AUTHORIZATION");
  }

  @Test void visibleRequiresExactPromotionAndReportedCounts() throws Exception {
    var v=produce();
    var lot=v.at("/request/lot");
    var outcome=JSON.createObjectNode().put("status","COMPLETE").put("represented",1).put("rows",2);
    outcome.set("lot",lot);
    outcome.putArray("excluded").addObject().put("reason","test").put("count",1);
    outcome.putArray("blocks");
    outcome.putArray("anomalies").addObject().put("count",2);
    outcome.put("outcomeHash",hash(outcome));
    var head=RowCsvGrant.headQuery(lot);
    for(String k:List.of("sequenceNo","lotId","ingestionRunId")) head.set(k,lot.get(k));
    head.set("outcomeHash",outcome.get("outcomeHash"));
    head.put("visibleHash",hash(JSON.createArrayNode().add("visible").add(head.get("outcomeHash"))));
    assertThat(RowCsvGrant.promoted(outcome,head)).isTrue();
    var request=(ObjectNode)v.get("request");
    var base=(ObjectNode)request.get("base");
    assertThat(RowCsvExecution.reconcileHead(request,true,null,null,List.of(base,head))).isEqualTo(head);
    assertThat(RowCsvExecution.reconcileHead(request,true,head,outcome,List.of(head))).isEqualTo(head);
    assertThatThrownBy(()->RowCsvExecution.reconcileHead(request,false,null,null,List.of(head)))
        .isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->RowCsvExecution.reconcileHead(request,true,head,outcome,List.of(base)))
        .isInstanceOfSatisfying(it.comune.trieste.ouf.onboarding.domain.DomainFailure.class,e->assertThat(e.status().value()).isEqualTo(503));
    var other=head.deepCopy().put("outcomeHash",hash(head));
    other.put("visibleHash",hash(JSON.createArrayNode().add("visible").add(other.get("outcomeHash"))));
    assertThatThrownBy(()->RowCsvExecution.reconcileHead(request,true,null,outcome,List.of(other)))
        .isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->RowCsvExecution.reconcileHead(request,true,head,null,List.of(other)))
        .isInstanceOf(SecurityException.class);
    assertThat(RowCsvGrant.promoted(outcome,head.deepCopy().put("lotId",id(133)))).isFalse();
    assertThatThrownBy(()->RowCsvGrant.promoted(outcome,head.deepCopy().put("visibleHash",hash(head))))
        .isInstanceOf(IllegalArgumentException.class);
    var out=new HashMap<String,Object>();
    RowCsvExecution.describe(out,"VISIBLE",lot.get("scope"),outcome);
    assertThat(out).containsEntry("represented",1L).containsEntry("excluded",1L).containsEntry("anomalies",2L)
        .containsEntry("blocks",0).containsEntry("publicationRef",lot.at("/scope/bundleRef").asText())
        .containsEntry("canonicalType",lot.at("/scope/typeCode").asText());
    assertThat(((Map<?,?>)out.get("next")).get("action")).isEqualTo("DONE");
  }

  @Test void mismatchedAssetsUninstalledJobsAndExpiredGrantsAreRejected() throws Exception {
    var v=produce();
    var archive=v.at("/install/candidate");
    ObjectNode swapped=archive.get("asset").deepCopy();
    swapped.putArray("rowGroups").add("missing");
    assertThatThrownBy(()->RowLotCommands.install(UUID.randomUUID(),(ObjectNode)archive,swapped))
        .hasMessage("CSV_HASH");
    var p=(ObjectNode)v.get("preflight");
    var proofs=archive.at("/evidence/attestations");
    var job=(ObjectNode)v.at("/ONBOARDING/installed");
    RowPeriodicGrant.verifyJob(job,p,proofs.at("/1/attestationRef"));
    assertThatThrownBy(()->RowPeriodicGrant.verifyJob(job.put("state","READY"),p,proofs.at("/1/attestationRef")))
        .isInstanceOf(IllegalArgumentException.class);
    var now=java.time.Instant.parse("2026-01-15T10:00:00Z");
    assertThatThrownBy(()->RowCsvGrant.pair(p,(ObjectNode)v.get("request"),(ObjectNode)v.get("check"),proofs,
        (ObjectNode)v.at("/pair/grant/events"),now,now)).hasMessage("CSV_GRANT_BINDING");
    var grant=(ObjectNode)v.at("/pair/grant");
    assertThat(RowIngestionDecision.response(grant,"AUTHORIZATION",false).path("allowed").booleanValue()).isFalse();
  }

  @Test void bothReadCapabilitiesAreRegisteredForTheCurrentPolicy() throws Exception {
    var catalogue=JSON.readTree(Files.readAllBytes(Path.of("catalogue/row-model-v2-capabilities.json")));
    for(String owner:List.of("onboarding","authorization")) {
      var scope="ouf."+owner+".ingestion-decision.read";
      assertThat(catalogue.findValuesAsText("capabilityId")).containsOnlyOnce(scope);
    }
  }

  @Test void partialAndOpenPairsNeverGoOnTheWire() throws Exception {
    ObjectNode pair=produce().get("pair").deepCopy();
    assertThat(RowIngestionDecision.wire(pair)).isNotEmpty();
    for(String key:List.of("grant","command")) {
      var bad=pair.deepCopy();
      bad.remove(key);
      assertThatThrownBy(()->RowIngestionDecision.wire(bad)).isInstanceOf(IllegalArgumentException.class);
    }
    for(String pointer:List.of("","/grant","/command","/grant/fileProof","/grant/lot")) {
      var bad=pair.deepCopy();
      ((ObjectNode)bad.at(pointer)).put("extra",true);
      assertThatThrownBy(()->RowIngestionDecision.wire(bad)).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test void ownReadOfBothUdpDocumentsAndNoConsentOnHeadDrift() throws Exception {
    var vector=produce();
    var channel=org.mockito.Mockito.mock(RowControlGateway.class);
    var worker=new RowCsvExecution(null,null,Optional.of(channel),null,null,null,null,null,null);
    var p=vector.get("preflight");
    String tenant=p.at("/scope/tenant").asText(),source=p.at("/scope/sourceId").asText();
    org.springframework.test.util.ReflectionTestUtils.setField(worker,"tenant",tenant);
    var calls=new ArrayList<String>();
    org.mockito.Mockito.when(channel.csvCall(org.mockito.Mockito.eq(tenant),org.mockito.Mockito.eq(source),
        org.mockito.Mockito.anyString(),org.mockito.Mockito.eq("UDP"),org.mockito.Mockito.anyString(),
        org.mockito.Mockito.any(),org.mockito.Mockito.any())).thenAnswer(call->{
      var role=call.getArgument(2,String.class);
      var op=call.getArgument(4,String.class);
      calls.add(role+"/"+op);
      String key=op.toLowerCase(Locale.ROOT);
      assertThat(call.getArgument(5,ObjectNode.class)).isEqualTo(vector.path(role).path(key+"Query"));
      return vector.path(role).get(key);
    });
    java.util.function.Consumer<String> observe=role->org.springframework.test.util.ReflectionTestUtils.invokeMethod(
        worker,"observe",role,source,p,vector.at("/install/candidate/evidence/attestations"),vector.get("request"));
    observe.accept("ONBOARDING");
    ((ObjectNode)vector.get("AUTHORIZATION")).set("head",((ObjectNode)vector.at("/request/base")).deepCopy().put("partitionKey","foreign"));
    assertThatThrownBy(()->observe.accept("AUTHORIZATION")).hasMessage("CSV_HEAD");
    assertThat(calls).containsExactly("ONBOARDING/INSTALLED","ONBOARDING/HEAD","AUTHORIZATION/INSTALLED","AUTHORIZATION/HEAD");
  }

  @Test void ownPromotionBeforeLocalReceiptCanBeReconciled() throws Exception {
    var v=produce();
    var channel=org.mockito.Mockito.mock(RowControlGateway.class);
    var worker=new RowCsvExecution(null,null,Optional.of(channel),null,null,null,null,null,null);
    var p=v.get("preflight");
    String tenant=p.at("/scope/tenant").asText(),source=p.at("/scope/sourceId").asText();
    org.springframework.test.util.ReflectionTestUtils.setField(worker,"tenant",tenant);
    var lot=v.at("/request/lot");
    var head=RowCsvGrant.headQuery(lot);
    for(String k:List.of("sequenceNo","lotId","ingestionRunId")) head.set(k,lot.get(k));
    head.put("outcomeHash",hash(lot));
    head.put("visibleHash",hash(JSON.createArrayNode().add("visible").add(head.get("outcomeHash"))));
    org.mockito.Mockito.when(channel.csvCall(org.mockito.Mockito.eq(tenant),org.mockito.Mockito.eq(source),
        org.mockito.Mockito.anyString(),org.mockito.Mockito.eq("UDP"),org.mockito.Mockito.anyString(),
        org.mockito.Mockito.any(),org.mockito.Mockito.any())).thenAnswer(call->
          "HEAD".equals(call.getArgument(4))?head:v.at("/ONBOARDING/installed"));
    Runnable observe=()->org.springframework.test.util.ReflectionTestUtils.invokeMethod(worker,"observe","ONBOARDING",
        source,p,v.at("/install/candidate/evidence/attestations"),v.get("request"));
    observe.run();
    head.put("ingestionRunId",id(999));
    assertThatThrownBy(observe::run).hasMessage("CSV_HEAD");
  }

  @Test void grantEndpointAndDurablePublicationWorker() throws Exception {
    assertThat(Class.forName("it.comune.trieste.ouf.onboarding.application.RowCsvExecution")).isNotNull();
    assertThat(Files.readString(Path.of("src/main/java/it/comune/trieste/ouf/onboarding/api/RowAuthorityApi.java")))
        .contains("onboarding/lot-grants");
  }

  @Test void twoUnregisteredCsvShareTheSamePreparationButNotTheirGrants() throws Exception {
    var first=produce("Luna");
    var second=produce("Sole");
    var keys=new HashSet<RowControlGateway.Key>();
    var files=new HashSet<String>();
    for(var v:List.of(first,second)) {
      var facts=(ObjectNode)v.get("preflight");
      var candidate=(ObjectNode)v.get("check");
      String source=facts.at("/scope/sourceId").asText();
      keys.add(RowControlGateway.csvKey(new RowControlGateway.Key(facts.at("/scope/tenant").asText(),
          source,"ONBOARDING","INGESTION_RUNTIME","PREFLIGHT")));
      var ref=candidate.at("/publication/extractionProfile/runtime/stagingRef").asText();
      CsvExecutionAccess.verifyCandidate(candidate,facts,ref);
      assertThatThrownBy(()->CsvExecutionAccess.verifyCandidate(candidate,facts,ref+"other")).isInstanceOf(SecurityException.class);
      assertThatThrownBy(()->CsvExecutionAccess.verifyCandidate(candidate,facts.deepCopy().put("candidateHash",hash(facts)),ref))
          .isInstanceOf(SecurityException.class);
      files.add(v.at("/pair/grant/fileProof/fileHash").asText());
      var pair=(ObjectNode)v.get("pair");
      RowCsvGrant.validatePair(pair);
      assertThat(v.at("/ONBOARDING/answer/grantHash")).isEqualTo(v.at("/AUTHORIZATION/answer/grantHash"));
      var lot=pair.at("/command/lot");
      var outcome=JSON.createObjectNode().put("status","COMPLETE").put("represented",2).put("rows",2);
      outcome.set("lot",lot);
      for(String k:List.of("blocks","anomalies","excluded")) outcome.putArray(k);
      outcome.put("outcomeHash",hash(outcome));
      var head=RowCsvGrant.headQuery(lot);
      for(String k:List.of("sequenceNo","lotId","ingestionRunId")) head.set(k,lot.get(k));
      head.set("outcomeHash",outcome.get("outcomeHash"));
      head.put("visibleHash",hash(JSON.createArrayNode().add("visible").add(head.get("outcomeHash"))));
      assertThat(RowCsvGrant.promoted(outcome,head)).isTrue();
      var out=new HashMap<String,Object>();
      RowCsvExecution.describe(out,"VISIBLE",lot.get("scope"),outcome);
      assertThat(out).containsEntry("state","VISIBLE").containsEntry("represented",2L);
    }
    assertThat(keys).hasSize(1);
    assertThat(files).hasSize(2);
    assertThatThrownBy(()->CsvExecutionAccess.verifyCandidate((ObjectNode)first.get("check"),
        (ObjectNode)second.get("preflight"),"staging://fixture/Luna")).isInstanceOf(SecurityException.class);
  }
}
