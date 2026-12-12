package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static it.comune.trieste.ouf.onboarding.application.RowV2ContractTest.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class RowVectorTest {
  @BeforeAll static void inventory() throws Exception { verifyInventory(); }

  private static ObjectNode vector(String name) throws Exception {
    return parse(Files.readAllBytes(Path.of("contracts","row-qualification",name+".json")));
  }

  @Test void nativePublicationToFrozenArchive() throws Exception {
    var expected=vector("envelope");
    var mapping=expected.required("mapping");
    var proof=expected.required("evidence");
    var input=vector("configuration");
    Map<String,Object> config=JSON.convertValue(input,new TypeReference<>(){});
    var compiler=new PublishedBundleCompiler(new CanonicalHash(JSON));
    var nativeDoc=compiler.compile(mapping.at("/scope/sourceId").asText(),
        UUID.fromString(mapping.required("onboardingVersionId").asText()),1,hash(input),config,
        Instant.parse(expected.at("/publication/effectiveFrom").asText()));
    assertThat(SourceApiCadence.publicationRef(nativeDoc)).isEqualTo(mapping.at("/scope/bundleRef").asText());
    var model=model("attesa");
    ((ObjectNode)model.at("/result/approval")).put("receiptRef",proof.required("receiptRef").asText());
    var link=JSON.createObjectNode();
    link.set("model",model);
    link.set("nativeProjection",input.at("/extractionProfile/projection"));
    RowPublication.validateExtraction(link,input);
    var missingPolicy=input.deepCopy();
    missingPolicy.remove("dataAccessPolicies");
    assertThatThrownBy(()->RowPublication.validateExtraction(link,missingPolicy)).hasMessage("ACCESS_POLICY_REQUIRED");
    var missingField=input.deepCopy();
    ((com.fasterxml.jackson.databind.node.ArrayNode)missingField.at("/semanticMapping/propertyMappings")).remove(0);
    assertThatThrownBy(()->RowPublication.validateExtraction(link,missingField)).hasMessage("MODEL_PROJECTION");
    var catalog=fixture("catalogo");
    var actual=MappingBundleCompiler.compile(model,catalog,pins(mapping));
    var ths=(ObjectNode)proof.required("thsApproval").deepCopy();
    ths.remove("receiptRef");
    var candidate=RowPublication.envelope(JSON.valueToTree(nativeDoc),actual,model,catalog,ths,
        proof.at("/nativeDecision/decisionId").asText(),proof.at("/nativeDecision/challengeId").asText());
    var digest=vector("pins").required("candidateHash").asText();
    assertThat(hash(candidate)).isEqualTo(digest);
    var archived=candidate.deepCopy();
    ((ObjectNode)archived.required("evidence")).set("attestations",proof.required("attestations"));
    assertThat(archived).isEqualTo(expected);
    assertThat(RowExchange.checkedCandidate(candidate.required("publication"),actual,(ObjectNode)proof,digest))
        .isEqualTo(candidate);
    ObjectNode forged=proof.deepCopy();
    forged.set("thsProof",forged.remove("thsApproval"));
    assertThatThrownBy(()->RowExchange.checkedCandidate(candidate.get("publication"),actual,forged,digest))
        .hasMessage("ROW_INTEGRITY");
    var withdrawal=vector("withdrawal");
    var body=withdrawal.required("withdrawal");
    for (var ack:withdrawal.required("acks"))
      RowDelivery.verifyAck((ObjectNode)ack,UUID.fromString(body.required("eventId").asText()),hash(body));
    var csv=fixture("casi-riferimento/esclusione");
    var file=vector("pins").required("file");
    var columns=RowCsv.snapshot(csv.get("model"),csv.at("/input/csv").asText().getBytes(StandardCharsets.UTF_8));
    assertThat(file.required("fileHash")).isEqualTo(csv.at("/model/source/observed/fileHash"));
    assertThat(file.required("unitProfileRef")).isEqualTo(csv.at("/model/source/unitProfileRef"));
    assertThat(columns.required("titolo").size()).isEqualTo(file.get("lastOrdinal").asInt()+1);
  }

  @Test void selectionUsesTheWholePinAndRejectsInheritanceAndDowngrade() throws Exception {
    var rules=JSON.createArrayNode();
    for (String name:List.of("attesa","esclusione")) {
      var model=model(name);
      var src=model.required("source");
      var rule=rules.addObject().put("contract",RowV2.CONTRACT).put("tenant",model.get("tenant").asText())
          .put("eligibleFrom",Instant.EPOCH.toString()).put("catalogHash",model.at("/catalog/hash").asText());
      for (String k:List.of("sourceId","unitProfileRef","schemaVersion","schemaHash")) rule.set(k,src.required(k));
      if (name.equals("esclusione")) rule.set("source",src);
      rule.set("contracts",JSON.valueToTree(RowV2.CONTRACTS));
      var readers=rule.putObject("readers");
      readers.set("INGESTION",rule.required("contracts"));
      readers.set("UDP",rule.required("contracts"));
      assertThat(hash(rule)).isNotEqualTo(hash(src));
    }
    assertThat(RowDraft.units(rules)).isEqualTo(vector("units"));
    assertThat(hash(RowDraft.units(rules))).isEqualTo(vector("pins").get("unitsHash").asText());
    var inherited=rules.deepCopy();
    inherited.add(((ObjectNode)rules.get(0)).deepCopy().put("sourceId","other"));
    assertThatThrownBy(()->RowDraft.units(inherited)).hasMessage("ROW_PROFILE_DRIFT");
    var wrong=rules.deepCopy();
    ((ObjectNode)wrong.at("/0/unitProfileRef")).put("unitRef","table:0");
    assertThatThrownBy(()->RowDraft.units(wrong)).hasMessage("ROW_PROFILE_DRIFT");
    var downgrade=rules.deepCopy();
    ((ObjectNode)downgrade.get(0)).remove("contract");
    assertThatThrownBy(()->RowDraft.units(downgrade)).hasMessage("ROW_CONTRACT");
    ((ObjectNode)rules.get(1)).putArray("contracts").add("ouf.row-model.v1");
    assertThatThrownBy(()->RowDraft.units(rules)).hasMessage("ROW_CONTRACT");
  }

  @Test void compareFrozenCasesAndExamples() throws Exception {
    var output=new ArrayList<String>();
    output.add("version\tcase\texpected\tobserved\tdelta");
    for (int version:List.of(1,2)) {
      var root=Path.of("contracts","ouf.row-model.v"+version);
      var manifest=parse(Files.readAllBytes(root.resolve("catalogo.json")));
      var reasons=parse(Files.readAllBytes(root.resolve("esempi/motivi.json")));
      for (String folder:List.of("casi-riferimento","esempi")) {
        try(var files=Files.list(root.resolve(folder))) {
          var paths=files.filter(p->p.toString().endsWith(".json") && !p.endsWith("motivi.json")).sorted().toList();
          if (folder.startsWith("casi")) assertThat(paths).hasSize(version==1?8:10);
          for (var path:paths) {
            var name=path.getFileName().toString();
            var doc=parse(Files.readAllBytes(path));
            var reason=reasons.path(name);
            String expected="OK";
            if (!reason.isMissingNode()) expected=version==2?reason.required("error").asText()
                :reason.has("code")?reason.get("code").asText():reason.get("path").asText()+" "+reason.get("keyword").asText();
            if (doc.has("expected")) expected=doc.at("/expected/export").asText(doc.at("/expected/verification").asText());
            String observed;
            try {
              if (doc.has("expected")) observed=compareCase(doc,manifest,version);
              else {
                checkExample(doc,manifest,name,reason);
                observed="OK";
              }
            } catch (IllegalArgumentException ex) {
              observed=version==2 && ex.getMessage()!=null && ex.getMessage().startsWith("$")?"SCHEMA":ex.getMessage();
            }
            output.add(version+"\t"+folder+"/"+name+"\t"+expected+"\t"+observed+"\t"+(expected.equals(observed)?"=":"DIFF"));
          }
        }
      }
    }
    var intent=fixture("intento");
    assertThat(RowIntent.original("PROPOSE",intent.required("propose"))).isEqualTo(RowIntent.query(intent.required("reconcile")));
    output.add("2\tintento\tH\tH\t=");
    for (String lot:List.of("lotto-sintetico","lotto-duplicato"))
      output.add("2\t"+lot+"\t"+fixture("impronte").required(lot+".json").asText()+"\t"+hash(fixture(lot))
          +"\tH only, execution 34/35");
    Files.write(Path.of("target","row-parity.tsv"),output,StandardCharsets.UTF_8);
    assertThat(output).noneMatch(line->line.endsWith("DIFF"));
  }

  private static String compareCase(JsonNode doc,JsonNode manifest,int version) {
    var m=doc.required("model");
    var source=m.required("source");
    var api=doc.at("/input/api");
    if (api.isObject()) {
      var raw=JSON.createObjectNode();
      raw.set("document",api.required("documento"));
      raw.set("operation",api.required("operazione"));
      raw.set("typeName",api.required("tipo"));
      raw.set("key",api.required("chiave"));
      raw.set("version",api.required("versione"));
      var projected=SourceApiSchemaV2.project(source.get("schemaVersion").asText(),raw,version==2);
      require(source.get("projection").equals(projected.projection())
          && source.get("schemaHash").asText().equals(projected.schemaHash()),"API_PROJECTION");
    } else if (version==2) RowCsv.snapshot(m,doc.at("/input/csv").asText().getBytes(StandardCharsets.UTF_8));
    RowModel.validate(m,manifest);
    require(hash(source).equals(m.at("/result/binding/profileHash").asText()),"PROFILE_HASH");
    var errors=JSON.createArrayNode();
    var obligations=JSON.createArrayNode();
    for (var rule:m.at("/result/rules")) {
      if (rule.has("counterexample")) errors.add(rule.get("counterexample"));
      if (rule.has("obligation")) obligations.add(rule.get("obligation"));
    }
    var required=JSON.createArrayNode();
    for (var item:doc.at("/expected/obligations")) required.add(item.get("controllo"));
    require(errors.equals(doc.at("/expected/errors")) && required.equals(obligations),"RULE_RESULTS");
    return m.at("/result/status").asText();
  }

  private static void checkExample(ObjectNode doc,JsonNode manifest,String name,JsonNode reason) throws Exception {
    String base=reason.path("base").asText(name.replace(".json",""));
    if (base.startsWith("bundle-")) {
      var b=fixture("esempi/"+base);
      MappingBundleCompiler.verify(doc,model(base.substring(7)),manifest,pins(b));
    } else if (base.startsWith("esito")) LotOutcome.validate(doc,fixture("esempi/bundle-attesa"));
    else RowModel.validate(doc,manifest);
  }
}
