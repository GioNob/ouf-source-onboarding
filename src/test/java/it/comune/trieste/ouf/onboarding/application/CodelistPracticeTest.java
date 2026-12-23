package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

import java.nio.file.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CodelistPracticeTest {
  static final Path ROOT=Path.of("contracts","ouf.codelist.v1");

  @Test void onlyRealRuleChangesRequireRecheckingTheVocabulary() throws Exception {
    var prior=new RowCsvSemanticFixture().real;
    var next=prior.deepCopy().put("revision",2);
    var other=(ObjectNode)next.at("/plan/leaves/2");
    other.put("reason","Revised");
    var change=next.withObject("/plan/change").put("kind","ERROR").put("previousRevision",1)
        .put("previousBasisHash",hash(prior));
    for (String key:List.of("fields","recheck")) change.putArray(key).add(other.get("field"));
    change.putArray("newCollisions");
    var code=(ObjectNode)next.at("/plan/leaves/1/codelist");
    code.withObject("/rule").put("ruleVersion",2);
    code.put("ruleHash",hash(code.get("rule"))).put("evidenceRef","urn:test:new");
    code.withObject("/verification").put("receiptHash",hash(next));
    RowModel.checkChange(next,prior);
    for (String path:List.of("/match/criterion","/vocabulary/schemeIri","/branchIri",
        "/normalization/case","/vocabulary/indexHash")) {
      var changed=next.deepCopy();
      var rule=(ObjectNode)changed.at("/plan/leaves/1/codelist/rule");
      int split=path.lastIndexOf('/');
      ((ObjectNode)rule.at(path.substring(0,split))).put(path.substring(split+1),"changed");
      assertEquals("RECHECK_DEPENDENCIES",assertThrows(IllegalArgumentException.class,
          ()->RowModel.checkChange(changed,prior),path).getMessage());
    }
  }

  static ObjectNode vector(String name) throws Exception {
    return parse(Files.readAllBytes(ROOT.resolve("vectors").resolve(name).resolve("case.json")));
  }

  static void check(JsonNode v) {
    var descriptor=v.required("descriptor");
    RowSchema.Codes.MODEL.part("valueMap",descriptor);
    if (!v.has("proposal")) {
      RowSchema.V2.part("valueMap",descriptor);
      return;
    }
    var p=v.get("proposal");
    var published=v.get("published");
    RowSchema.Codes.RULE.verify(published);
    var c=CodelistPractice.candidate(p,v.get("evidence"),v.get("receipt"),published.required("rule"));
    require(c.get("verification").equals(published.get("verification"))
        && c.get("ruleHash").equals(published.get("ruleHash")),"CODELIST_PIN");
    RowSchema.Codes.SUMMARY.verify(v.get("summary"));
    require(CodelistEvidence.summary(v.get("receipt")).equals(v.get("summary")),"CODELIST_PIN");
    var leaf=JSON.createObjectNode().put("reader","VALUE_MAP_V2");
    leaf.set("field",p.get("field"));
    leaf.set("dependsOn",p.get("dependsOn"));
    leaf.set("valueMapRef",descriptor.get("valueMapRef"));
    leaf.set("codelist",c);
    var target=leaf.putObject("target").put("role","CONCEPT");
    target.set("propertyIri",p.get("propertyIri"));
    target.set("node",p.get("node"));
    CodelistPractice.binding(leaf,descriptor,published.at("/rule/publicationSetId"));
  }

  @Test void allFrozenVectorsAndOwnerRejections() throws Exception {
    int seen=0;
    try (var dirs=Files.list(ROOT.resolve("vectors"))) {
      for (var dir:dirs.sorted().toList()) {
        var v=vector(dir.getFileName().toString());
        check(v);
        seen++;
        for (var reject:v.path("reject")) {
          String path=reject.get("path").asText();
          if (!path.matches("/(receipt|evidence|descriptor|proposal|summary)(/.*)?|/published/(verification.*|approval|ruleHash)")) continue;
          var changed=v.deepCopy();
          int cut=path.lastIndexOf('/');
          ObjectNode parent=(ObjectNode)changed.at(path.substring(0,cut));
          String key=path.substring(cut+1);
          if (reject.path("remove").asBoolean()) parent.remove(key);
          else parent.set(key,reject.required("set"));
          assertThrows(IllegalArgumentException.class,()->check(changed),dir+" "+path);
        }
      }
    }
    assertEquals(18,seen);
  }

  @Test void anIndexOfAnotherRevisionIsNotAccepted() throws Exception {
    var evidence=parse(Files.readAllBytes(Path.of("contracts/ouf.codelist-exchange.v1/vectors.json")))
        .at("/CHECK_I/request/body/evidence");
    var plan=evidence.at("/model/plan");
    assertEquals(1,RowModel.maps(plan,evidence.get("manifest"),true).size());
    ((ObjectNode)plan.at("/valueMaps/0")).put("revisionId","00000000-0000-4000-8000-0000000000ff");
    assertThrows(IllegalArgumentException.class,()->RowModel.maps(plan,evidence.get("manifest"),true));
  }

  @Test void aChangeRefersToTheVerifiedBasisOfTheSameRevision() throws Exception {
    var prior=(ObjectNode)parse(Files.readAllBytes(Path.of("contracts/ouf.codelist-exchange.v1/vectors.json")))
        .at("/CHECK_I/request/body/evidence/model");
    var verified=RowModel.binding(prior).get("basisHash");
    String sent="sha256:"+"a".repeat(64);
    var proposed=JSON.createObjectNode();
    var change=proposed.putObject("plan").putObject("change").put("previousBasisHash",sent);
    change.set("previousRevision",prior.get("revision"));
    var untouched=proposed.deepCopy();
    CodelistPractice.previousBasis(proposed,prior,"sha256:"+"b".repeat(64));
    assertEquals(untouched,proposed);
    change.put("previousRevision",prior.get("revision").asInt()+1);
    CodelistPractice.previousBasis(proposed,prior,sent);
    assertEquals(sent,change.get("previousBasisHash").asText());
    change.set("previousRevision",prior.get("revision"));
    CodelistPractice.previousBasis(proposed,prior,sent);
    assertEquals(verified,change.get("previousBasisHash"));
  }

  @Test void manifestAndBundledSchemasAreByteIdentical() throws Exception {
    var files=parse(Files.readAllBytes(ROOT.resolve("manifest.json"))).required("files");
    var names=files.fieldNames();
    while (names.hasNext()) {
      String name=names.next();
      var bytes=Files.readAllBytes(ROOT.resolve(name));
      assertEquals(files.get(name).asText(),"sha256:"+HexFormat.of().formatHex(
          java.security.MessageDigest.getInstance("SHA-256").digest(bytes)),name);
      if (name.endsWith(".schema.json")) try (var in=getClass().getResourceAsStream("/contracts/"+name)) {
        if (in!=null) assertArrayEquals(bytes,in.readAllBytes(),name);
      }
    }
  }

  @Test void csvPreservesOriginalAndReconcilesPartialCoverage() throws Exception {
    var v=vector("10-partial-coverage");
    ObjectNode e=v.required("evidence").deepCopy();
    var field=e.get("field").asText();
    var source=JSON.createObjectNode();
    source.putObject("observed").put("rowCount",5).set("fileHash",e.get("inputHash"));
    var columns=JSON.createObjectNode();
    var values=columns.putArray(field);
    for (var item:e.get("observations"))
      for (int i=0;i<item.get("frequency").asInt();i++) values.add(item.get("original"));
    var expected=e.remove("observations");
    e.remove("evidenceRef");
    var actual=CodelistEvidence.csv(e,source,v.get("proposal"),columns,expected.get(0).get("referenceDate").asText());
    assertEquals(expected,actual.get("observations"));
    var receipt=v.get("receipt");
    assertThrows(IllegalArgumentException.class,()->CodelistEvidence.validate(actual,receipt));
    ((ObjectNode)v.at("/published/rule/normalization")).removeAll();
    assertThrows(IllegalArgumentException.class,()->check(v));
  }
}
