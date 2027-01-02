package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

class NativeExchangeTest {
  private final PublishedBundleCompiler compiler=new PublishedBundleCompiler(new CanonicalHash(JSON));
  private final Instant time=Instant.parse("2026-01-15T09:00:00Z");
  private final UUID practice=UUID.fromString("10000000-0000-4000-8000-000000000001");

  @Test void compileNativePublications() throws Exception {
    var check=parse(Files.readAllBytes(Path.of("contracts/ouf.codelist-exchange.v1/vectors.json")))
        .withObject("/CHECK_I/request/body");
    var reply=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json"))).withObject("/terms");
    var terms=JSON.createObjectNode();
    var classes=terms.putObject("semanticMapping").putArray("targetClasses");
    var bindings=terms.putArray("semanticReferenceBindings");
    for(var term:reply.required("terms")) {
      if("CLASS".equals(term.required("artifactType").asText()))
        classes.addObject().set("classIri",term.required("semanticId"));
      bindings.add(((ObjectNode)term).<ObjectNode>without("artifactType"));
    }
    var map=check.at("/evidence/model/plan/valueMaps/0");
    bindings.addObject().put("artifactType","VALUE_MAP").put("semanticId","urn:ouf:test:map")
        .put("semanticVersion","1.0.0").put("revisionId",map.required("revisionId").asText())
        .set("publicationSetId",check.at("/evidence/manifest/publicationSetId"));
    var output=JSON.createObjectNode();
    output.set("nativeApi",api(terms));
    output.set("nativeCsv",csv(check,terms));
    Files.writeString(Path.of("target/native-publications.json"),canonical(output));
    var vectors=JSON.readTree(Files.readAllBytes(Path.of("contracts/ouf.codelist-exchange.v1/native-vectors.json")));
    for(String name:List.of("nativeApi","nativeCsv")) {
      var frozen=vectors.required(name).required("publication");
      var actual=output.required(name);
      org.junit.jupiter.api.Assertions.assertArrayEquals(canonical(frozen).getBytes(StandardCharsets.UTF_8),
          canonical(actual).getBytes(StandardCharsets.UTF_8),name);
      org.junit.jupiter.api.Assertions.assertEquals(hash(frozen),hash(actual),name);
    }
  }

  private ObjectNode csv(ObjectNode check,ObjectNode terms) {
    var raw="sigla;titolo\nM01;X-A\nM02;X-B\n".getBytes(StandardCharsets.UTF_8);
    var model=check.withObject("/evidence/model");
    model.set("source",RowCsv.source("prisma-csv",model.at("/source/unitProfileRef"),"prisma-projection-1",";",raw));
    model.withObject("/result").set("binding",RowModel.binding(model));
    var decision=check.at("/evidence/nativeDecision");
    var approval=new RowCsvCompiler.Approval(practice,UUID.fromString(decision.get("challengeId").asText()),
        UUID.fromString(decision.get("decisionId").asText()),hash(model),8,model,check.withObject("/evidence/manifest"),
        terms,check.at("/mapping/generation").asText(),"staging://fixture/approved",time,"test","policy:fixture");
    return RowCsvCompiler.compile(compiler,approval,raw).withObject("/publication");
  }

  private ObjectNode api(ObjectNode terms) throws Exception {
    var input=parse(Files.readAllBytes(Path.of("contracts/row-qualification/configuration.json")));
    input.putObject("sourceObjectIdentityPolicy").putArray("sourceFields").add("id");
    var pins=terms.withArray("semanticReferenceBindings").deepCopy();
    pins.remove(pins.size()-1);
    input.set("semanticReferenceBindings",pins);
    var semantic=input.withObject("/semanticMapping");
    semantic.putArray("targetClasses").addObject().put("ontologyId","prisma").put("ontologyVersion","1")
        .put("classIri",pins.get(0).get("semanticId").asText());
    var refs=semantic.putArray("semanticRefs");
    for(var pin:pins) refs.add(pin.get("semanticId").asText()+"@"+pin.get("semanticVersion").asText());
    input.withObject("/bundle").put("createdFromOnboardingVersion",practice.toString())
        .put("effectiveFrom",time.toString()).put("checksum","sha256:pending").put("status","APPROVED");
    var profile=input.withObject("/extractionProfile");
    var sync=profile.withObject("/sync").put("deletions","EXPLICIT").put("maxLateness","PT1M");
    var selection=profile.get("selection");
    var ref=selection.get("unitProfileRef");
    var snapshot=JSON.createObjectNode().put("status","READY").put("source_id",profile.get("sourceId").asText());
    snapshot.set("profile_id",ref.get("profileId"));
    snapshot.set("profile_version",ref.get("profileVersion"));
    snapshot.set("schema_hash",ref.get("schemaHash"));
    snapshot.set("binding_ref",selection.get("bindingRef"));
    snapshot.set("collection",selection.get("collection"));
    snapshot.set("epoch",sync.get("epoch"));
    snapshot.set("schema_version",sync.get("schemaVersion"));
    snapshot.set("fields_sha256",sync.get("fieldsSha256"));
    snapshot.set("extraction",sync);
    snapshot.putObject("source_schema").set("entry",sync);
    snapshot.set("unit_profile",profile.get("runtime"));
    var config=SourceApiCompilation.compile(JSON.convertValue(input,new TypeReference<>(){}),
        JSON.convertValue(snapshot,new TypeReference<>(){}),SourceApiCompilation.Policy.defaults("Europe/Rome"));
    String source=profile.get("sourceId").asText();
    var errors=new ConfigurationValidator().validate(source,config).findings().stream()
        .filter(f->"ERROR".equals(f.severity())).toList();
    org.junit.jupiter.api.Assertions.assertEquals(List.of(),errors);
    return JSON.valueToTree(compiler.compile(source,practice,1,
        hash(JSON.valueToTree(config)),config,time,true));
  }
}
