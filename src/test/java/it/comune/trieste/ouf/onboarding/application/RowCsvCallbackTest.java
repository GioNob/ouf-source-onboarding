package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RowCsvCallbackTest {
  @ParameterizedTest
  @CsvSource({"false,false","true,false","false,true","true,true"})
  void semanticCopiesNegotiationToBothCallbacks(boolean codes,boolean typed) throws Exception {
    var messages=new RowCsvSemanticFixture().messages(codes,typed);
    var scope=messages.scope();
    var basis=messages.basis();
    var page=messages.page();
    var attest=messages.attest();
    var readers=typed?new CodelistPractice.Readers("a".repeat(64),scope.analysisId(),17):null;
    RowModel.validate(attest.get("model"),attest.get("manifest"));
    assertThat(RowDraft.basis(attest.get("model"))).isEqualTo(basis);
    for (var body:List.of(page,attest)) {
      RowModelService.checkCallbackNegotiation(body,basis,codes,scope,readers);
      var invalid=new ArrayList<ObjectNode>();
      for (var field:List.of("batchId","expectedRevision","extensions")) {
        var changed=body.deepCopy();
        if (changed.has(field)) changed.remove(field);
        else changed.putNull(field);
        invalid.add(changed);
      }
      invalid.add(body.deepCopy().put("batchId","b".repeat(64)).put("expectedRevision",17));
      if (!typed) invalid.add(body.deepCopy().put("batchId","a".repeat(64)).put("expectedRevision",17));
      invalid.add(body.deepCopy().put("batchId","a".repeat(64)).put("expectedRevision",18));
      invalid.add(body.deepCopy().put("expectedRevision","17"));
      invalid.add(body.deepCopy().put("extensions","ouf.codelist.v1"));
      for (var values:List.of(List.of(),List.of("other"),List.of("ouf.codelist.v1","ouf.codelist.v1"))) {
        var changed=body.deepCopy();
        changed.set("extensions",JSON.valueToTree(values));
        invalid.add(changed);
      }
      if (codes) assertThatThrownBy(()->RowModelService.checkCallbackNegotiation(body,basis,false,scope,readers))
          .hasMessage("ROW_COMPATIBILITY");
      else {
        var extra=body.deepCopy();
        CodelistPractice.negotiate(extra);
        invalid.add(extra);
      }
      for (var changed:invalid) assertThatThrownBy(()->RowModelService.checkCallbackNegotiation(changed,basis,true,scope,readers))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test void verifiedRuleSurvivesTermsApprovalAndBundle() throws Exception {
    var fixture=new RowCsvSemanticFixture();
    var real=fixture.real;
    var manifest=fixture.manifest;
    byte[] csv="identificativo;finitura;denominazione\n1;A;Uno\n2;B;Due\n".getBytes(StandardCharsets.UTF_8);
    var source=RowCsv.source(real.at("/source/sourceId").asText(),real.at("/source/unitProfileRef"),"banco-1",";",csv);
    real.set("source",source);
    ((ObjectNode)real.at("/evidence/0")).set("detail",source.at("/observed/fileHash"));
    ObjectNode model=fixture.attest(JSON.createObjectNode().set("basis",real),true).get("model").deepCopy();
    RowModel.validate(model,manifest);
    assertThat(RowDraft.basis(model)).isEqualTo(real);
    var pin=JSON.createObjectNode().put("generation","g").put("practiceRef",UUID.randomUUID().toString());
    pin.set("catalog",real.get("catalog"));
    var approval=new RowCsvCompiler.Approval(UUID.fromString(pin.get("practiceRef").asText()),UUID.randomUUID(),
        UUID.randomUUID(),hash(pin),1,model,manifest,fixture.configuration(model,pin),"g","object://staging/test",
        Instant.parse("2026-03-01T00:00:00Z"),"test","urn:test:policy");
    var check=RowCsvCompiler.compile(new PublishedBundleCompiler(new CanonicalHash(JSON)),approval,csv);
    var bundle=check.required("mapping");
    MappingBundleCompiler.verify(bundle,check.at("/evidence/model"),manifest,RowV2ContractTest.pins(bundle));
    assertThat(bundle.at("/include/1/codelist/rule")).isEqualTo(real.at("/plan/leaves/1/codelist/rule"));
    assertThat(bundle.at("/include/1/codelist/approval/decision").asText()).isEqualTo("APPROVE");
    ((ObjectNode)model.at("/plan/leaves/1/codelist")).put("evidenceRef","urn:test:changed");
    assertThat(RowDraft.basis(model)).isNotEqualTo(real);
    assertThatThrownBy(()->RowModel.validate(model,manifest)).hasMessage("STALE_BINDING");
  }
}
