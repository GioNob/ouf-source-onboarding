package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class CodelistV2Test {
  private static final Path ROOT=Path.of("contracts","ouf.codelist.v2");
  private static final String V2="ouf.codelist.v2";
  private static final String UNSUPPORTED="CODELIST_VERSION_UNSUPPORTED";

  private static ObjectNode read(String path) throws Exception {
    return parse(Files.readAllBytes(ROOT.resolve(path)));
  }

  private static CodelistV2.Resolver compile(JsonNode vector) {
    return new CodelistV2().verify(vector.get("manifest"),vector.get("pages"),vector.get("published"),
        vector.get("receipt"),vector.get("evidence"));
  }

  @Test void allRowsAndMutations() throws Exception {
    try (var files=Files.list(ROOT.resolve("vectors"))) {
      var paths=files.sorted().toList();
      assertEquals(12,paths.size());
      for (var path:paths) {
        var vector=parse(Files.readAllBytes(path));
        vector.setAll(read("index.json"));
        var resolver=compile(vector);
        for (var example:vector.required("cases")) {
          var expected=example.get("expected");
          RowSchema.CodesV2.V2.verify(expected);
          assertEquals(expected,resolver.resolve(example.get("input")),example.path("id").asText());
        }
        for (var reject:vector.required("reject")) {
          var changed=vector.deepCopy();
          String pointer=reject.get("path").asText();
          int slash=pointer.lastIndexOf('/');
          var parent=changed.requiredAt(pointer.substring(0,slash));
          String key=pointer.substring(slash+1);
          if (parent instanceof ObjectNode object) object.set(key,reject.get("set"));
          else ((com.fasterxml.jackson.databind.node.ArrayNode)parent).set(Integer.parseInt(key),reject.get("set"));
          var ex=assertThrows(IllegalArgumentException.class,()->compile(changed),pointer);
          assertEquals(reject.get("error").asText(),ex.getMessage().startsWith("$")?"SCHEMA":ex.getMessage(),pointer);
        }
      }
    }
  }

  @Test void explicitAgreementAtEveryStage() throws Exception {
    var vectors=JSON.readTree(Files.readAllBytes(ROOT.resolve("negotiation.json")));
    assertEquals(25,vectors.size());
    for (var test:vectors) {
      var message=test.get("message");
      var stage=CodelistProfiles.Stage.valueOf(message.get("stage").asText());
      String pinned=test.get("pinned").asText();
      Runnable check=test.get("supportsV2").asBoolean()
          ? ()->new CodelistV2().negotiate(stage,message,pinned)
          : ()->CodelistProfiles.negotiate(stage,message,pinned,false);
      if ("ACCEPT".equals(test.get("expected").asText())) check.run();
      else unsupported(check);
    }
  }

  @Test void evenRehashedDriftIsRejected() throws Exception {
    var vector=read("vectors/11-observed.json");
    vector.setAll(read("index.json"));
    var receipt=vector.withObject("/receipt");
    var verification=vector.withObject("/published/verification");
    var context=vector.withObject("/evidence/context");
    context.put("sourceCurrent",false);
    receipt.put("sourceCurrent",false).put("evidenceHash",hash(vector.get("evidence")));
    verification.put("receiptHash",hash(receipt));
    assertEquals("CODELIST_DATE",assertThrows(IllegalArgumentException.class,()->compile(vector)).getMessage());
    context.put("sourceCurrent",true);
    receipt.put("sourceCurrent",true).put("evidenceHash",hash(vector.get("evidence")));
    receipt.withObject("/rows").put("matched",0);
    verification.put("receiptHash",hash(receipt));
    assertEquals("CODELIST_COVERAGE",assertThrows(IllegalArgumentException.class,()->compile(vector)).getMessage());
  }

  @Test void featureIsOptIn() {
    var runner=new org.springframework.boot.test.context.runner.ApplicationContextRunner()
        .withUserConfiguration(CodelistV2.class);
    runner.run(context->assertTrue(context.getBeansOfType(CodelistV2.class).isEmpty()));
    runner.withPropertyValues("ouf.onboarding.row-model.codelist-v2-enabled=true")
        .run(context->assertEquals(1,context.getBeansOfType(CodelistV2.class).size()));
  }

  @Test void aSecondPageCannotRepeatAnIriOrChangeGenerationEvenWithFreshHashes() throws Exception {
    var vector=read("vectors/01-lexical.json");
    vector.setAll(read("index.json"));
    var pages=vector.withArray("/pages");
    var manifest=vector.withObject("/manifest");
    var first=pages.get(0);
    ObjectNode second=first.deepCopy();
    var extra=second.put("number",1).putArray("concepts");
    var concepts=vector.withArray("/pages/0/concepts");
    ObjectNode copy=concepts.get(0).deepCopy();
    copy.putArray("intervals");
    while (concepts.size()<256) concepts.add(copy.deepCopy().put("iri","urn:fixture:z"+(1000+concepts.size())));
    extra.add(copy.put("iri","urn:fixture:zz"));
    pages.add(second);
    var refs=manifest.put("conceptCount",257).putArray("pages");
    refs.addObject().put("number",0).put("conceptCount",256).put("pageHash",hash(first));
    var last=refs.addObject().put("number",1).put("conceptCount",1);
    var rule=vector.withObject("/published/rule");
    Runnable refresh=()->{
      last.put("pageHash",hash(second));
      manifest.put("snapshotHash",CodelistIndexV2.snapshotHash(manifest,pages));
      rule.set("snapshotHash",manifest.get("snapshotHash"));
      manifest.remove("indexHash");
      manifest.put("indexHash",hash(manifest));
      rule.set("indexHash",manifest.get("indexHash"));
    };
    refresh.run();
    assertEquals(257,CodelistIndexV2.reconstruct(manifest,pages,rule).size());
    copy.put("iri","urn:fixture:zzz");
    last.put("pageHash",hash(second));
    manifest.remove("indexHash");
    manifest.put("indexHash",hash(manifest));
    rule.set("indexHash",manifest.get("indexHash"));
    assertEquals("CODELIST_SNAPSHOT_HASH",assertThrows(IllegalArgumentException.class,
        ()->CodelistIndexV2.reconstruct(manifest,pages,rule)).getMessage());
    copy.set("iri",concepts.get(255).get("iri"));
    refresh.run();
    assertEquals("CODELIST_INDEX_ORDER",assertThrows(IllegalArgumentException.class,
        ()->CodelistIndexV2.reconstruct(manifest,pages,rule)).getMessage());
    second.put("generation","urn:fixture:unrelated");
    refresh.run();
    assertEquals("CODELIST_PAGE_BINDING",assertThrows(IllegalArgumentException.class,
        ()->CodelistIndexV2.reconstruct(manifest,pages,rule)).getMessage());
  }

  @Test void closedNestedShapesAndNoPartialStableProof() throws Exception {
    var vector=read("vectors/01-lexical.json");
    var schema=RowSchema.CodesV2.V2;
    var value=vector.withObject("/cases/0/expected");
    value.put("stableIri","urn:fixture:invented");
    assertThrows(IllegalArgumentException.class,()->schema.verify(value));
    var receipt=vector.withObject("/receipt");
    receipt.withObject("/rows").put("other",1);
    assertThrows(IllegalArgumentException.class,()->schema.verify(receipt));
    var index=read("index.json");
    index.withObject("/pages/0/concepts/0/identifiers/0/identifierType").put("datatype","urn:fixture:datatype");
    assertThrows(IllegalArgumentException.class,()->schema.verify(index.at("/pages/0")));
    assertThrows(IllegalArgumentException.class,()->schema.verify(vector.withObject("/published").putNull("identityPolicy")));
  }

  @Test void closedContractAndFrozenCases() throws Exception {
    var schema=parse(Files.readAllBytes(ROOT.resolve("ouf.codelist.v2.schema.json")));
    for (String name:List.of("manifest","page","published","receipt","value","negotiation"))
      assertTrue(schema.required("$defs").has(name),name);
    var manifest=read("manifest.json");
    assertEquals(V2,manifest.get("version").asText());
    var digest=java.security.MessageDigest.getInstance("SHA-256");
    var files=manifest.required("files");
    try (var all=Files.walk(ROOT)) {
      var paths=all.filter(Files::isRegularFile).filter(p->!p.equals(ROOT.resolve("manifest.json"))).toList();
      assertEquals(files.size(),paths.size());
      for (var path:paths) {
        String key=ROOT.relativize(path).toString().replace('\\','/');
        assertEquals(files.required(key).asText(),"sha256:"+HexFormat.of().formatHex(digest.digest(Files.readAllBytes(path))),key);
      }
    }
  }

  private static void unsupported(Runnable action) {
    assertEquals(UNSUPPORTED,assertThrows(IllegalArgumentException.class,action::run).getMessage());
  }

  @Test void legacyPinAndVerifyCannotBeDowngraded() {
    var msg=JSON.createObjectNode();
    msg.putArray("extensions").add(V2);
    unsupported(()->CodelistPractice.requireProfile(msg));
    unsupported(()->CodelistPractice.negotiate(msg));
    assertEquals(V2,msg.at("/extensions/0").asText());
    var basis=JSON.createObjectNode();
    basis.putObject("plan").putArray("leaves").addObject().putObject("codelist")
        .put("contract","ouf.codelist.proposal.v2");
    unsupported(()->CodelistPractice.proposed(basis));
  }

  @Test void checkInstallAndGrantRejectVersionDrift() throws Exception {
    var data=parse(Files.readAllBytes(Path.of("contracts","ouf.codelist-exchange.v1","vectors.json")));
    ObjectNode check=data.requiredAt("/CHECK_I/request/body").deepCopy();
    var proofs=check.withObject("/evidence").putArray("attestations");
    for (String key:List.of("CHECK_I","CHECK_U")) proofs.add(data.required(key).at("/response/body").deepCopy());
    ((ObjectNode)proofs.get(0)).putArray("extensions").add(V2);
    unsupported(()->RowGateway.verify(proofs,check.get("mapping")));
    unsupported(()->RowLotCommands.install(UUID.randomUUID(),check,check.get("asset")));
    ((ObjectNode)proofs.get(1)).putArray("extensions").add(V2);
    var facts=check.withObject("/mapping").deepCopy().put("candidateHash",hash(check));
    unsupported(()->RowCsvGrant.installedQuery(facts,proofs));
    unsupported(()->RowPeriodicGrant.profileFields(proofs.get(1),Set.of(),true));
  }

  @Test void rejectMixedChecksBeforeCallingReaders() throws Exception {
    var data=parse(Files.readAllBytes(Path.of("contracts","ouf.codelist-exchange.v1","vectors.json")));
    ObjectNode check=data.requiredAt("/CHECK_I/request/body").deepCopy();
    CodelistProfiles.checkCandidate(check,false);
    check.withObject("/evidence/model/plan/leaves/1/codelist").put("contract","ouf.codelist.rule.v2");
    var transport=org.mockito.Mockito.mock(RowControlGateway.class);
    unsupported(()->new RowGateway(Optional.of(transport)).attest(check.at("/mapping/scope/tenant").asText(),check));
    org.mockito.Mockito.verifyNoInteractions(transport);
  }
}
