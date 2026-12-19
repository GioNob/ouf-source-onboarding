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
