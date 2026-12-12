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
  static ObjectNode model(String name) throws Exception { return (ObjectNode)fixture("casi-riferimento/"+name).required("model"); }

  @BeforeAll static void verifyInventory() throws Exception {
    var inventory=fixture("impronte");
    try (var files=Files.walk(ROOT)) {
      var paths=files.filter(f -> f.toString().endsWith(".json") && !f.endsWith("impronte.json")).toList();
      assertThat(paths).hasSize(inventory.size());
      for (var f:paths) {
        String key=ROOT.relativize(f).toString().replace('\\','/');
        assertThat(hash(parse(Files.readAllBytes(f)))).as(key).isEqualTo(inventory.required(key).asText());
      }
    }
  }

  private static MappingBundleCompiler.Publication pins(JsonNode b) {
    return new MappingBundleCompiler.Publication(b.get("scope"),b.path("onboardingVersionId").asText(),
        b.get("configurationHash").asText(),b.get("configRevision").longValue(),b.get("generation").asText(),
        b.at("/source/sourceSchemaRef").asText(),b.get("authorityPolicyRef").asText(),
        b.get("changeRepresentationProfile").asText(),b.get("projections"));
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
        else if (base.startsWith("esito")) LotOutcome.validate(invalid,fixture("esempi/bundle-attesa"));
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
    var event=fixture("esempi/"+name);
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
    var columns=RowCsv.snapshot(m,bytes);
    assertThat(columns.has("collaudo")).isFalse();
    String h=hash(m.get("source"));
    var first=RowCsv.page(m,columns,h,0,1);
    assertThat(first.at("/columns/sigla/0").asText()).isEqualTo("M01");
    assertThat(first.get("nextOffset").asInt()).isOne();
    var last=RowCsv.page(m,columns,h,1,1);
    assertThat(last.at("/columns/titolo/0").asText()).isEqualTo("Ombra");
    assertThat(last.get("nextOffset").isNull()).isTrue();
    assertThatThrownBy(() -> RowCsv.snapshot(model("prima"),bytes)).hasMessage("VALUE_EVIDENCE_MISSING");
    bytes[0]++;
    assertThatThrownBy(() -> RowCsv.snapshot(m,bytes)).hasMessage("CSV_HASH");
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
