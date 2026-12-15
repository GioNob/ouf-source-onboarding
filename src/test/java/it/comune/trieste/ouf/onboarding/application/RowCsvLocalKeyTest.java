package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.onboarding.domain.CanonicalHash;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RowCsvLocalKeyTest {
  static final Path ROOT=Path.of("contracts/ouf.row-model.v2/csv-130");
  static final Map<String,String> FILES=Map.of("V1","128-01-local.json","V2","128-02-composite.json","V3","128-03-property.json");
  static ObjectNode vector(String name) throws Exception {
    return parse(Files.readAllBytes(ROOT.resolve(FILES.get(name))));
  }

  @Test void otherSemanticPassesCannotAttestTheRecordClass() throws Exception {
    var revision=vector("V1").get("revision1");
    var model=revision.at("/reviewInput/model");
    var rules=(ArrayNode)model.at("/result/rules");
    rules.removeIf(rule->"RECORD_CLASS".equals(rule.path("code").asText()));
    assertThat(model.at("/result/status").asText()).isEqualTo("PASS");
    assertThat(rules).anyMatch(rule->"SEMANTIC".equals(rule.path("owner").asText())
        && "PASS".equals(rule.path("status").asText()));
    assertThatThrownBy(()->RowModel.validate(model,revision.at("/evidence/manifest"),true))
        .hasMessage("SEMANTIC_REQUIRED");
  }

  @Test void exactCopies() throws Exception {
    var inventory=parse(Files.readAllBytes(ROOT.resolve("impronte.json")));
    assertThat(inventory.size()).isEqualTo(6);
    for(var entry:inventory.properties()) {
      var name=entry.getKey();
      var schema=name.endsWith(".schema.json");
      var bytes=Files.readAllBytes((schema?ROOT.getParent():ROOT).resolve(name));
      var digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
      assertThat("sha256:"+digest).as(name).isEqualTo(entry.getValue().asText());
      if(schema) try(var in=RowSchema.class.getResourceAsStream("/contracts/"+name)) {
        assertThat(in.readAllBytes()).isEqualTo(bytes);
      }
    }
  }

  static ObjectNode compile(ObjectNode v,JsonNode r) {
    return compile(v,r,true);
  }

  static ObjectNode compile(ObjectNode v,JsonNode r,boolean enabled) {
    var review=r.get("reviewInput");
    var pub=r.get("configuration");
    var decision=r.at("/evidence/nativeDecision");
    var a=new RowCsvCompiler.Approval(UUID.fromString(pub.path("bundleId").asText()),
        UUID.fromString(decision.path("challengeId").asText()),UUID.fromString(decision.path("decisionId").asText()),
        hash(review),decision.path("configRevision").asInt(),review.get("model").deepCopy(),
        r.at("/evidence/manifest").deepCopy(),review.get("configuration").deepCopy(),review.at("/pin/generation").asText(),
        pub.at("/extractionProfile/runtime/stagingRef").asText(),Instant.parse(pub.path("activatedAt").asText()),
        pub.path("environment").asText(),r.at("/mapping/authorityPolicyRef").asText());
    return RowCsvCompiler.compile(new PublishedBundleCompiler(new CanonicalHash(JSON)),a,
        v.path("csv").asText().getBytes(StandardCharsets.UTF_8),enabled);
  }

  static ObjectNode candidate(JsonNode r) {
    var out=JSON.createObjectNode();
    out.set("publication",r.get("configuration"));
    for(String k:List.of("mapping","evidence","asset")) out.set(k,r.get(k));
    return out;
  }

  @ParameterizedTest @CsvSource({"V1,1","V1,2","V2,1","V2,2","V3,1","V3,2"})
  void vectors(String name,int revision) throws Exception {
    var v=vector(name);
    var r=v.get("revision"+revision);
    var model=r.get("model");
    var review=r.get("reviewInput");
    var manifest=r.at("/evidence/manifest");
    var pin=review.get("pin");
    var basis=RowDraft.basis(model);
    var mapping=r.get("mapping");
    var hashes=r.get("hashes");
    assertThat(RowDraft.basis(review.get("model"))).isEqualTo(basis);
    assertThat(hash(basis)).isEqualTo(hashes.path("basisHash").asText());
    assertThat(hash(model.get("plan"))).isEqualTo(hashes.path("planHash").asText());
    assertThat(hash(model.get("source"))).isEqualTo(hashes.path("profileHash").asText());
    assertThat(hash(model.at("/result/rules"))).isEqualTo(hashes.path("rulesHash").asText());
    assertThat(hash(review)).isEqualTo(hashes.path("configurationHash").asText());
    assertThat(hash(r.get("evidence"))).isEqualTo(hashes.path("evidenceHash").asText());
    assertThat(hash(candidate(r))).isEqualTo(hashes.path("candidateHash").asText());
    ObjectNode publication=r.get("configuration").deepCopy();
    assertThat(publication.remove("checksum")).isEqualTo(hashes.get("checksum"));
    assertThat(hash(publication)).isEqualTo(hashes.path("checksum").asText());
    if(!name.equals("V3")) {
      assertThatThrownBy(()->RowModel.validate(model,manifest)).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(()->RowSchema.BUNDLE.verify(mapping)).isInstanceOf(IllegalArgumentException.class);
    } else RowModel.validate(model,manifest);
    RowModel.validate(review.get("model"),manifest,true);
    RowModel.validate(model,manifest,true);
    var prior=RowDraft.basis(v.at("/revision1/model"));
    if(revision==1) {
      assertThat(RowDraft.first(UUID.fromString(model.path("analysisId").asText()),pin,model.get("source"),basis,null,true)).isEqualTo(basis);
    } else {
      var command=RowCsvAccess.parseCommand(JSON.writeValueAsBytes(v.get("accessCommand")),null);
      assertThat(RowCsvAccess.revise(prior,command,JSON.createObjectNode())).isEqualTo(basis);
    }
    var raw=v.path("csv").asText().getBytes(StandardCharsets.UTF_8);
    var frozen=RowCsv.freeze(model,raw);
    assertThat(frozen.asset()).isEqualTo(r.get("asset"));
    var page=RowCsv.page(model,frozen.columns(),hash(model.get("source")),0,512);
    assertThat(page.get("columns")).isEqualTo(frozen.columns());
    RowCsv.keys(model,frozen.columns(),true);
    var terms=new RowCsvTerms(model,pin,true);
    var reply=terms.request();
    assertThat(reply.path("terms").toString()).doesNotContain(RowV2.DATASET);
    reply.set("terms",review.at("/configuration/semanticReferenceBindings"));
    assertThat(terms.configuration(reply)).isEqualTo(review.get("configuration"));
    assertThat(MappingBundleCompiler.compile(model,manifest,RowV2ContractTest.pins(mapping),true)).isEqualTo(mapping);
    RowPublication.executionPins(r.get("configuration"),mapping,manifest,true);
    var actual=compile(v,r);
    if(name.equals("V3")) assertThat(canonical(compile(v,r,false))).isEqualTo(canonical(actual));
    else assertThatThrownBy(()->compile(v,r,false)).hasMessage("RECORD_KEY");
    for(String path:List.of("/asset","/evidence/model","/mapping/include","/mapping/groups",
        "/publication/extractionProfile/projection","/publication/extractionProfile/runtime/udp/resolution",
        "/publication/dataAccessPolicies","/publication/semanticMapping","/publication/sourceObjectIdentityPolicy"))
      assertThat(actual.at(path)).as(path).isEqualTo(candidate(r).at(path));
  }

  @ParameterizedTest @CsvSource({"V1,1","V1,2","V2,1","V2,2","V3,1","V3,2"})
  void fullPublicationParity(String name,int revision) throws Exception {
    var v=vector(name);
    var r=v.get("revision"+revision);
    var actual=compile(v,r);
    var differences=new ArrayList<String>();
    differences("",actual,candidate(r),differences);
    assertThat(hash(actual)).as("Differenze %s",differences).isEqualTo(r.at("/hashes/candidateHash").asText());
    assertThat(actual).isEqualTo(candidate(r));
  }

  static void differences(String path,JsonNode a,JsonNode b,List<String> out) {
    if (a.equals(b)) return;
    if (a.isObject() && b.isObject()) {
      var keys=new TreeSet<String>();
      a.fieldNames().forEachRemaining(keys::add);
      b.fieldNames().forEachRemaining(keys::add);
      for (var k:keys) differences(path+"/"+k,a.path(k),b.path(k),out);
    } else if (a.isArray() && b.isArray() && a.size()==b.size()) {
      for (int i=0;i<a.size();i++) differences(path+"/"+i,a.get(i),b.get(i),out);
    } else out.add(path);
  }


  @Test void orderRoleAndOriginRequireACompleteOrderedRecheck() throws Exception {
    var v=vector("V2");
    var prior=RowDraft.basis(v.at("/revision1/model"));
    var next=prior.deepCopy().put("revision",2);
    var pin=v.at("/revision1/reviewInput/pin");
    var analysis=UUID.fromString(next.path("analysisId").asText());
    var plan=(ObjectNode)next.get("plan");
    ((ObjectNode)plan.at("/groups/0")).putArray("key").add("zona").add("numero");
    var change=(ObjectNode)parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")))
        .at("/rounds/1/proposal/basis/plan/change");
    plan.set("change",change);
    change.put("previousBasisHash",hash(prior)).putArray("fields").add("numero");
    change.putArray("recheck").add("numero").add("zona").add("titolo");
    assertThatThrownBy(()->RowDraft.first(analysis,pin,next.get("source"),next,prior,true)).hasMessage("RECHECK_DEPENDENCIES");
    change.set("recheck",next.at("/source/projection/header"));
    assertThat(RowDraft.first(analysis,pin,next.get("source"),next,prior,true)).isEqualTo(next);
    ((ObjectNode)prior.at("/plan/leaves/0/target")).put("role","IDENTITY").put("propertyIri","urn:zona");
    assertThat(RowModel.collisions(next,prior)).isEmpty();
    change.put("previousBasisHash",hash(prior));
    ((ObjectNode)plan.at("/groups/0")).set("key",prior.at("/plan/groups/0/key"));
    change.putArray("recheck").add("zona").add("numero");
    assertThatThrownBy(()->RowDraft.first(analysis,pin,next.get("source"),next,prior,true)).hasMessage("RECHECK_DEPENDENCIES");
  }

  @Test void mixedTupleKeepsOnlyRealPropertiesAndNoCanonicalKey() throws Exception {
    var v=vector("V2");
    var r=v.get("revision1");
    var model=(ObjectNode)r.at("/reviewInput/model");
    ((ObjectNode)model.at("/plan/leaves/0/target")).put("role","IDENTITY").put("propertyIri","urn:zona");
    ((ObjectNode)model.get("result")).set("binding",RowModel.binding(model));
    var terms=new RowCsvTerms(model,r.at("/reviewInput/pin"),true);
    var reply=terms.request();
    ArrayNode bindings=r.at("/reviewInput/configuration/semanticReferenceBindings").deepCopy();
    bindings.add(((ObjectNode)bindings.get(1)).deepCopy().put("semanticId","urn:zona")
        .put("revisionId","10000000-0000-4000-8000-000000000033"));
    reply.set("terms",bindings);
    ((ObjectNode)r.get("reviewInput")).set("configuration",terms.configuration(reply));
    var candidate=compile(v,r);
    assertThat(candidate.at("/publication/extractionProfile/runtime/udp/resolution").size()).isEqualTo(4);
    assertThat(candidate.at("/publication/semanticMapping/propertyMappings"))
        .extracting(p->p.path("sourceField").asText()).containsExactly("zona","titolo");
    assertThat(candidate.at("/mapping/include/1")).isEqualTo(model.at("/plan/leaves/1"));
    assertThat(candidate.get("asset")).isEqualTo(r.get("asset"));
    var at=Instant.parse("2026-01-02T00:00:00Z");
    var profile=new RowPeriodicGrant.Profile("client-o",hash(model),RowCsvGrant.CONTENT,at.plusSeconds(3600));
    var facts=RowCsvGrant.preflight(candidate,profile,at);
    var restored=parse(canonical(candidate).getBytes(StandardCharsets.UTF_8));
    assertThat(RowCsvGrant.preflight(restored,profile,at)).isEqualTo(facts);
    MappingBundleCompiler.verify(restored.get("mapping"),restored.at("/evidence/model"),restored.at("/evidence/manifest"),
        RowV2ContractTest.pins(restored.get("mapping")),true);
  }

  @Test void groupLocalUniquenessAndCompleteness() throws Exception {
    var v=vector("V1");
    var model=RowDraft.basis(v.at("/revision1/model"));
    var columns=RowCsv.snapshot(model,v.path("csv").asText().getBytes(StandardCharsets.UTF_8));
    ((ArrayNode)columns.get("id_sede")).set(1,TextNode.valueOf("007"));
    var groups=(ArrayNode)model.at("/plan/groups");
    var second=((ObjectNode)groups.get(0)).deepCopy().put("id","second");
    second.withArray("when").addObject().put("field","titolo").putArray("in").add("Due");
    groups.add(second);
    RowCsv.keys(model,columns,true);
    ((ArrayNode)columns.get("id_sede")).set(1,NullNode.instance);
    assertThatThrownBy(()->RowCsv.keys(model,columns,true)).hasMessage("KEY_INCOMPLETE");
    second.put("action","EXCLUDE").remove(List.of("key","classIri","scope"));
    RowCsv.keys(model,columns,true);
  }

  static ObjectNode patched(JsonNode mutation) throws Exception {
    var v=vector(mutation.path("vector").asText());
    for (var op:mutation.path("patch")) {
      var path=op.path("path").asText();
      int split=path.lastIndexOf('/');
      String key=path.substring(split+1).replace("~1","/").replace("~0","~");
      var parent=v.requiredAt(path.substring(0,split));
      boolean remove="remove".equals(op.path("op").asText());
      if (parent instanceof ArrayNode list) {
        if ("-".equals(key)) list.add(op.required("value"));
        else if (remove) assertThat(list.remove(Integer.parseInt(key))).isNotNull();
        else list.set(Integer.parseInt(key),op.required("value"));
      } else {
        var obj=(ObjectNode)parent;
        if(remove) assertThat(obj.remove(key)).isNotNull();
        else obj.set(key,op.required("value"));
      }
    }
    return v;
  }

  @TestFactory List<DynamicTest> mutations() throws Exception {
    var tests=new ArrayList<DynamicTest>();
    for(var m:JSON.readTree(Files.readAllBytes(ROOT.resolve("mutazioni.json")))) {
      var stage=m.path("stage").asText();
      if(!Set.of("row-schema","bundle-schema","plan","values","proposal","access","publication","binding","transition").contains(stage)) continue;
      tests.add(DynamicTest.dynamicTest(m.path("id").asText(),()->{
        var v=patched(m);
        var r=v.get("revision1");
        var next=v.get("revision2");
        var model=r.get("model");
        var context=m.get("context");
        var code=m.path("expectedCode").asText();
        if(stage.equals("values")) {
          // The shared codes belong to Semantic. Onboarding has its own local rechecks (§7.2).
          var columns=JSON.createObjectNode();
          for(var row:v.path("rawRows")) row.fields().forEachRemaining(e->columns.withArray(e.getKey()).add(e.getValue()));
          assertThatThrownBy(()->RowCsv.keys(model,columns,true)).hasMessage(
              "KEY_NOT_MINIMAL".equals(code) || m.path("id").asText().equals("trim-duplicate")?
              "KEY_UNIQUENESS_OR_MINIMALITY":"KEY_INCOMPLETE");
          return;
        }
        var failure=catchThrowable(()->{
          switch(stage) {
            case "row-schema" -> RowSchema.csvModel(model,true);
            case "bundle-schema" -> RowSchema.csvBundle(r.get("mapping"),true);
            case "plan" -> RowLocalKey.plan(model);
            case "proposal" -> RowV2.csvAccess(model,true);
            case "binding" -> RowLocalKey.binding(model);
            case "access" -> {
              var cmd=RowCsvAccess.parseCommand(JSON.writeValueAsBytes(v.get("accessCommand")),null);
              RowCsvAccess.authority(context.path("policyActive").asBoolean(true),context.path("authorized").asBoolean(true));
              if(context.has("prior")) RowCsvAccess.sameIntent(hash(context.get("prior")),hash(v.get("accessCommand")));
              RowCsvAccess.current(cmd,4,hash(r.get("reviewInput")));
              var warnings=JSON.createObjectNode();
              for (var ordinal:context.path("flagged")) warnings.put(model.at("/source/projection/header").get(ordinal.asInt()).asText(),"Avviso");
              if(context.path("personalDeclared").asBoolean()) warnings.put("titolo","Dati personali");
              RowCsvAccess.revise(RowDraft.basis(model),cmd,warnings);
            }
            case "transition" -> {
              RowCsvAccess.checkRevision(RowDraft.basis(model),v.get("accessRevision"),
                  RowDraft.basis(next.get("model")));
              RowCsvPractice.currentCard(7,hash(next.get("reviewInput")),next.at("/confirm/expectedVersion").asInt(),
                  next.at("/confirm/configurationHash").asText());
            }
            case "publication" -> RowPublication.executionPins(next.get("configuration"),next.get("mapping"),next.at("/evidence/manifest"),true);
            default -> fail(stage);
          }
        });
        if (code.equals("ROW_DENIED")) assertThat(failure).isInstanceOf(SecurityException.class);
        else if (failure instanceof it.comune.trieste.ouf.onboarding.domain.DomainFailure f) assertThat(f.code()).isEqualTo(code);
        else assertThat(failure).isInstanceOf(IllegalArgumentException.class).hasMessage(code);
      }));
    }
    assertThat(tests).hasSize(130);
    return tests;
  }

}
