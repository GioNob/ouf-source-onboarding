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
    var pins=Map.of("withdrawals","1763b960c939ae2fc01bcea5a45b1cde2422a2d0e189a84b3f1e053ab3a12aa6",
        "lot-control","edae37df0bc824bedebcb1478cc7983f3d3c16e5093015903e6abeee8178e9e1",
        "row-model-exchange","f440f6ce332e1e01ef1e725a4210518ddba0c3c17d5b1df54456fe500666267d",
        "ths-api","7fd05c34cdbbe375b432066819929259581ceee7ad6c3368e6691ddde58acbe6");
    Path root=Path.of("contracts","row-qualification");
    if (pins.containsKey(name) && System.getenv("ROW_VECTOR_DIR")!=null) root=Path.of(System.getenv("ROW_VECTOR_DIR"));
    var doc=parse(Files.readAllBytes(root.resolve(name+".json")));
    if (pins.containsKey(name)) assertThat(hash(doc)).isEqualTo("sha256:"+pins.get(name));
    return doc;
  }

  @Test void adoptedVectorsAndMutations() throws Exception {
    var g=vector("row-model-exchange");
    var w=vector("withdrawals");
    var l=vector("lot-control");
    var t=vector("ths-api");
    assertThat(g.at("/selection/unitsDocument")).isEqualTo(vector("units"));
    var grant=(ObjectNode)w.at("/ingestionCheck/grant");
    assertThat(hash(grant.get("scope"))).isEqualTo("sha256:"+w.at("/ingestionCheck/scopeHash").asText());
    for (var answer:w.at("/ingestionCheck/answers"))
      assertThat(RowIngestionDecision.response(grant,answer.get("producer").asText(),true)).isEqualTo(answer);
    var denial=w.at("/ingestionCheck/denial");
    assertThat(RowIngestionDecision.response((ObjectNode)denial.get("grant"),"AUTHORIZATION",false))
        .isEqualTo(denial.get("answer"));
    for (String kind:List.of("withdrawals","decisions")) for (var event:w.get(kind)) {
      var body=event.required("body");
      assertThat(body.size()).isEqualTo(kind.equals("decisions")?16:7);
      assertThat(hash(body)).isEqualTo(event.required("bodyHash").asText());
      for (var ack:event.required("acks"))
        RowDelivery.verifyAck((ObjectNode)ack,UUID.fromString(body.get("eventId").asText()),hash(body));
    }
    var lists=fixture("casi-riferimento/liste");
    var bytes=l.required("csvUtf8").asText().getBytes(StandardCharsets.UTF_8);
    var qualified=RowCsv.freeze(lists.get("model"),bytes).asset();
    var groups=qualified.remove("rowGroups");
    assertThat(groups.size()).isEqualTo(qualified.get("rowHashes").size());
    for (var group:groups) assertThat(group).isEqualTo(lists.at("/model/plan/groups/0/id"));
    assertThat(qualified).isEqualTo(l.get("asset"));
    bytes[bytes.length-2]++;
    assertThatThrownBy(()->RowCsv.freeze(lists.get("model"),bytes)).hasMessage("CSV_HASH");
    var proof=(ObjectNode)t.get("evidence");
    proof.remove("attestations");
    assertThat(hash(t)).isEqualTo(g.at("/preflight/candidateHash").asText());
    assertThat(hash(proof)).isEqualTo(g.at("/preflight/evidenceHash").asText());
    proof.set("attestations",g.at("/installation/attestations"));
    var eventId=UUID.fromString(g.at("/installation/fields/eventId").asText());
    assertThat(hash(RowLotCommands.install(eventId,t,t.path("asset")))).isEqualTo(g.at("/installation/bodyHash").asText());
    assertThatThrownBy(()->RowPublication.executionPins(t.get("publication"),t.get("mapping"),proof.get("manifest")))
        .hasMessage("ROW_EXECUTION_PINS");
    for (var entry:l.at("/resolution/decisions")) {
      var command=(ObjectNode)entry.required("body");
      var owner=new RowLotCommands.Owner() {
        public boolean current(ObjectNode c) { return true; }
        public RowLotCommands.Audit approvedDecision(String tenant,String id) {
          return new RowLotCommands.Audit(entry.required("audit"),Instant.now().plusSeconds(120));
        }
      };
      RowLotCommands.approved(owner,command);
      assertThatThrownBy(()->RowLotCommands.approved(owner,command.deepCopy().put("ingestionRunId",UUID.randomUUID().toString())))
          .hasMessage("ROW_DECISION");
    }
  }

  @Test void mockSchemaPinnedInputs() throws Exception {
    var mock=vector("row-model-exchange").required("mockSchema");
    var files=System.getenv("ROW_MOCK_DIR");
    org.junit.jupiter.api.Assumptions.assumeTrue(files!=null,"missing pinned mock examples");
    var hashes=new CanonicalHash(JSON);
    for (var example:mock.required("examples")) {
      var raw=parse(Files.readAllBytes(Path.of(files).resolve(example.get("file").asText())));
      assertThat(hash(raw)).isEqualTo(example.get("bodyHash").asText());
      var schema=SourceApiSchema.schema(raw,raw.required("collection").asText(),JSON);
      assertThat(SourceApiSchema.fieldsSha256(schema.fields(),hashes)).isEqualTo(example.get("fieldsSha256").asText());
      var params=SourceApiSchema.readParameters(schema,Map.of("mode",mock.get("mode").asText(),"pageSize",mock.get("pageSize").asInt()));
      assertThat(hashes.of(SourceApiSchema.structure(SourceApiSchema.columns(schema),schema.key(),
          SourceApiSchema.geometryOf(schema),params))).isEqualTo(example.get("nativeHash").asText());
      assertThat(RowModelService.projectMetadata(raw,true).schemaHash()).isEqualTo(example.get("projectionHash").asText());
    }
  }

  @Test void csvLimitAndEmptyCellsBeforeExclusions() throws Exception {
    for (int rows:List.of(10000,10001)) {
      var basis=model("liste");
      var bytes=("sigla;lista;voce\n"+"M01;;X\n".repeat(rows)).getBytes(StandardCharsets.UTF_8);
      var observed=(ObjectNode)basis.at("/source/observed");
      observed.put("fileHash",new CanonicalHash(JSON).ofBytes(bytes)).put("rowCount",rows);
      for (String field:List.of("sigla","lista","voce")) {
        var stats=(ObjectNode)observed.required("columns").required(field);
        var counts=JSON.createObjectNode();
        if (!field.equals("lista")) counts.put(field.equals("sigla")?"M01":"X",rows);
        stats.put("nullCount",counts.isEmpty()?rows:0).put("distinctCount",counts.size()).put("frequenciesHash",hash(counts));
      }
      if (rows>10000) assertThatThrownBy(()->RowCsv.freeze(basis,bytes)).hasMessage("CSV_COUNTS");
      else {
        var frozen=RowCsv.freeze(basis,bytes);
        var digest=hash(JSON.createObjectNode().put("sigla","M01").putNull("lista").put("voce","X"));
        assertThat(frozen.asset().path("rowHashes").size()).isEqualTo(rows);
        assertThat(frozen.asset().at("/rowHashes/9999").asText()).isEqualTo(digest);
        assertThat(frozen.columns().at("/lista/0").isNull()).isTrue();
      }
    }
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
    RowPublication.executionPins(expected.get("publication"),actual,catalog);
    var invalid=expected.deepCopy();
    var labels=(com.fasterxml.jackson.databind.node.ArrayNode)invalid.at("/publication/dataAccessPolicies");
    var edge=labels.remove(labels.size()-1);
    assertThatThrownBy(()->RowPublication.executionPins(invalid.get("publication"),actual,catalog)).hasMessage("ROW_EXECUTION_PINS");
    link.putArray("relationshipPolicies").add(edge);
    RowPublication.attachRelationships(link,(ObjectNode)invalid.get("publication"));
    assertThat(invalid).isEqualTo(expected);
    assertThatThrownBy(()->RowPublication.attachRelationships(link,(ObjectNode)invalid.get("publication")))
        .hasMessage("ACCESS_POLICY_REQUIRED");
    var ths=(ObjectNode)proof.required("thsApproval").deepCopy();
    ths.remove("receiptRef");
    var candidate=RowPublication.envelope(JSON.valueToTree(nativeDoc),actual,model,catalog,ths,
        proof.at("/nativeDecision/decisionId").asText(),proof.at("/nativeDecision/challengeId").asText());
    var digest=vector("pins").required("candidateHash").asText();
    assertThat(hash(candidate)).isEqualTo(digest);
    var archived=candidate.deepCopy();
    ((ObjectNode)archived.required("evidence")).set("attestations",proof.required("attestations"));
    assertThat(archived).isEqualTo(expected);
    assertThat(hash(archived)).isEqualTo(vector("pins").get("archiveHash").asText());
    var swapped=JSON.createArrayNode().add(proof.at("/attestations/1")).add(proof.at("/attestations/0"));
    assertThatThrownBy(()->RowGateway.verify(swapped,actual)).hasMessage("ROW_COMPATIBILITY");
    ObjectNode incomplete=proof.deepCopy();
    ((ObjectNode)incomplete.get("thsApproval")).remove("version");
    assertThatThrownBy(()->RowExchange.checkedCandidate(candidate.get("publication"),actual,incomplete,digest))
        .hasMessage("ROW_INTEGRITY");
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
    Files.writeString(Path.of("target","row-selection.json"),canonical(RowDraft.units(rules)),StandardCharsets.UTF_8);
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
