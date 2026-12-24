package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public final class RowCsvSemanticFixture {
  private final ObjectNode vector;
  final ObjectNode real;
  final ObjectNode manifest;

  public RowCsvSemanticFixture() throws Exception {
    vector=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    real=parse(Files.readAllBytes(Path.of("src/test/resources/row-csv-codelist-basis.json")));
    // A live catalog publishes neither turtle nor maps. The index descriptor stays in the plan.
    manifest=real.get("catalog").deepCopy();
    manifest.remove("hash");
    manifest.put("turtle","").putArray("valueMaps");
    require(hash(manifest).equals(real.at("/catalog/hash").asText()),"CATALOG_HASH");
  }

  ObjectNode attest(ObjectNode command,boolean codes) {
    var body=command.deepCopy();
    ObjectNode model=(ObjectNode)body.remove("basis");
    ObjectNode result=vector.at("/rounds/0/callback/model/result").deepCopy();
    ((ObjectNode)result.at("/rules/0")).set("fields",model.at("/source/projection/header"));
    result.set("binding",RowModel.binding(model));
    model.set("result",result);
    body.set("model",model);
    body.set("manifest",codes?manifest:vector.at("/rounds/0/callback/manifest"));
    body.set("generation",vector.at("/rounds/0/callback/generation"));
    return body;
  }

  public record Messages(RowModelArchive.Scope scope,ObjectNode basis,ObjectNode page,ObjectNode attest) {}

  public Messages messages(boolean codes,boolean typed) {
    ObjectNode basis=codes?real:vector.at("/rounds/0/assessment/basis").deepCopy();
    if (typed) {
      var source=basis.get("source");
      var csv=codes?"identificativo;finitura;denominazione\n1;A;Uno\n2;B;Due\n":vector.get("csv").asText();
      var proofs=RowCsv.prove(source.get("sourceId").asText(),source.get("unitProfileRef"),
          source.get("schemaVersion").asText(),source.at("/projection/delimiter").asText(),csv.getBytes(StandardCharsets.UTF_8),RowCsvReaderProofs.V1);
      basis.set("source",proofs.source());
      ((ObjectNode)basis.at("/evidence/0")).set("detail",proofs.full().get("fileHash"));
      basis.withArray("evidence").addObject().put("id","csv-typed-v1").put("kind","DECLARED")
          .put("ref",RowCsvReaderProofs.V1).put("detail",hash(proofs.transport()));
      RowDraft.readers(basis,proofs);
    }
    var scope=new RowModelArchive.Scope(UUID.randomUUID(),UUID.fromString(basis.required("analysisId").asText()));

    var command=JSON.createObjectNode().put("practiceRef",scope.practiceRef().toString())
        .put("analysisId",scope.analysisId().toString()).put("expectedVersion",2);
    command.set("basis",basis);
    if (typed) command.put("batchId","a".repeat(64)).put("expectedRevision",17);
    if (codes) command.putArray("extensions").add("ouf.codelist.v1");
    var page=command.deepCopy();
    page.remove("basis");
    page.put("profileHash",hash(basis.get("source"))).put("limit",100).put("offset",0L);
    return new Messages(scope,basis,parseBytes(page),parseBytes(attest(command,codes)));
  }

  private static ObjectNode parseBytes(ObjectNode message) {
    return RowModelService.request(RowModelService.csvBytes(message));
  }

  public ObjectNode configuration(ObjectNode model,ObjectNode pin) {
    var selection=new RowCsvTerms(model,pin);
    var reply=selection.request();
    var ids=reply.remove("terms");
    var terms=reply.putArray("terms");
    for (var id:ids) {
      // Semantic derives index maps from the verified rule. It publishes no such artifact.
      require(!id.asText().startsWith("urn:ouf:codelist:map:"),"ROW_TERM_NOT_IN_RELEASE");
      var type=id.equals(real.at("/plan/roots/record"))?"CLASS":"PROPERTY";
      terms.addObject().put("semanticId",id.asText()).put("artifactType",type).put("semanticVersion","1")
          .put("revisionId",UUID.randomUUID().toString())
          .set("publicationSetId",manifest.get("publicationSetId"));
    }
    return selection.configuration(reply);
  }
}
