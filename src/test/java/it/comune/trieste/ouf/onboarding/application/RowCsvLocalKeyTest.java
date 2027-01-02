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
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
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
    ObjectNode extended=mapping.deepCopy();
    extended.put("openLinksV1",true);
    var fullHash=hash(extended);
    RowSchema.csvBundle(extended,!name.equals("V3"));
    assertThat(hash(extended)).isEqualTo(fullHash);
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
    var frozen=RowCsvFiles.freeze(model,raw);
    assertThat(frozen.asset()).isEqualTo(r.get("asset"));
    var page=RowCsv.page(model,frozen.columns(),hash(model.get("source")),0,512);
    assertThat(page.get("columns")).isEqualTo(frozen.columns());
    RowCsvFiles.keys(model,frozen.columns(),true);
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
    assertThat(canonical(actual).getBytes(StandardCharsets.UTF_8))
        .isEqualTo(canonical(candidate(r)).getBytes(StandardCharsets.UTF_8));
    if(name.equals("V3"))
      assertThat(canonical(compile(v,r,false)).getBytes(StandardCharsets.UTF_8))
          .isEqualTo(canonical(candidate(r)).getBytes(StandardCharsets.UTF_8));
  }

  @ParameterizedTest @CsvSource({"V1,Teatro,Sede","V3,Museo,Collezione"})
  void sharedPropertyKeepsBothSources(String name,String root,String child) throws Exception {
    var v=vector(name).put("csv","id_sede;titolo;altro\n1;Uno;Due\n2;Tre;Quattro\n");
    var r=v.get("revision1");
    var review=r.get("reviewInput");
    var model=(ObjectNode)review.get("model");
    var pin=(ObjectNode)review.get("pin");
    var source=RowCsv.source(pin.get("sourceId").asText(),pin.get("unitProfileRef"),
        model.at("/source/schemaVersion").asText(),";",v.get("csv").asText().getBytes(StandardCharsets.UTF_8));
    model.set("source",source);
    pin.put("profileHash",hash(source)).set("fileHash",source.at("/observed/fileHash"));
    ((ObjectNode)model.at("/evidence/0")).set("detail",pin.get("fileHash"));
    String cls="urn:test:"+root;
    ((ObjectNode)model.at("/plan/roots")).put("record",cls);
    ((ObjectNode)model.at("/plan/groups/0")).put("classIri",cls);
    var node=((ArrayNode)model.at("/plan/nodes")).addObject().put("id","linked").put("parent","record")
        .put("portion","").put("reason","Oggetto collegato.");
    node.putArray("evidenceRefs").add("file");
    node.putArray("path").addObject().put("propertyIri","urn:test:link").put("classIri","urn:test:"+child)
        .put("optionalKey",false).put("direction","FORWARD").putArray("key");
    var leaves=(ArrayNode)model.at("/plan/leaves");
    var second=((ObjectNode)leaves.get(1)).deepCopy().put("field","altro");
    leaves.add(second);
    assertThatThrownBy(()->compile(v,r)).hasMessage("CSV_NATIVE_PROPERTY");
    ((ObjectNode)second.get("target")).put("node","linked");
    second.put("reader","INTEGER_V1");
    assertThatThrownBy(()->compile(v,r)).hasMessage("CSV_PROPERTY_DATATYPE_CONFLICT");
    second.put("reader","TEXT_NFC_TRIM_V1");
    assertThatThrownBy(()->compile(v,r)).hasMessage("CSV_PROPERTY_RULE_CONFLICT");
    second.put("reader","IDENTITY");
    var cmd=new RowCsvAccess.Command(hash(model),1,UUID.randomUUID(),List.of(1),List.of());
    assertThatThrownBy(()->RowCsvAccess.revise(model,cmd,JSON.createObjectNode()))
        .hasMessage("CSV_PROPERTY_ACCESS_CONFLICT");
    assertThat(second.path("dataAccessLabel").asText()).isEqualTo("RESTRICTED");
    var both=RowCsvAccess.revise(model,new RowCsvAccess.Command(hash(model),1,UUID.randomUUID(),
        List.of(1,2),List.of()),JSON.createObjectNode());
    for(int i:List.of(1,2)) assertThat(both.at("/plan/leaves/"+i+"/dataAccessLabel").asText()).isEqualTo("OPEN");
    ((ObjectNode)model.get("result")).set("binding",RowModel.binding(model));
    var check=compile(v,r);
    assertThat(canonical(compile(v,r))).isEqualTo(canonical(check));
    assertThat(check.at("/mapping/include")).isEqualTo(leaves);
    var pub=check.get("publication");
    int count=name.equals("V1")?1:2;
    assertThat(pub.at("/semanticMapping/propertyMappings").size()).isEqualTo(count+1);
    assertThat(pub.at("/extractionProfile/runtime/udp/materialization/properties").size()).isEqualTo(count);
    assertThat(pub.path("dataAccessPolicies").size()).isEqualTo(count+1);
    assertThat(check.at("/mapping/groups")).isEqualTo(model.at("/plan/groups"));
    var changed=model.deepCopy();
    ((ObjectNode)changed.at("/plan")).putObject("change").putArray("fields").add("altro");
    assertThat(RowModel.dependencies(changed,model)).containsExactly("altro");
    var sources=pub.at("/semanticMapping/propertyMappings");
    assertThat(sources.get(count-1).path("sourceField").asText()).isEqualTo("titolo");
    assertThat(sources.get(count).path("sourceField").asText()).isEqualTo("altro");
    assertThat(sources.get(count).get("targetPropertyIri")).isEqualTo(sources.get(count-1).get("targetPropertyIri"));
    ((ObjectNode)check.at("/mapping/include/2")).put("dataAccessLabel","OPEN").put("accessReason",RowV2.OPEN_REASON);
    assertThatThrownBy(()->RowPublication.executionPins(pub,check.get("mapping"),r.at("/evidence/manifest"),true))
        .hasMessage("ROW_EXECUTION_PINS");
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


  @ParameterizedTest @CsvSource({"DATE_DMY_V1,15/01/2026,16/01/2026,date","IDENTITY,Uno,Due,string","VALUE_MAP_V1,B,R,anyURI"})
  void localKeyWithItalianDateListOrMap(String reader,String first,String second,String type) throws Exception {
    var v=vector("V1").put("csv","id_sede;titolo\n 007 ;"+first+"\n7;"+second+"\n");
    var r=v.get("revision1");
    var review=(ObjectNode)r.get("reviewInput");
    var model=(ObjectNode)review.get("model");
    var pin=(ObjectNode)review.get("pin");
    var source=RowCsv.source(pin.get("sourceId").asText(),pin.get("unitProfileRef"),
        model.at("/source/schemaVersion").asText(),";",v.get("csv").asText().getBytes(StandardCharsets.UTF_8));
    model.set("source",source);
    pin.put("profileHash",hash(source)).set("fileHash",source.at("/observed/fileHash"));
    ((ObjectNode)model.at("/evidence/0")).set("detail",pin.get("fileHash"));
    var leaf=(ObjectNode)model.at("/plan/leaves/1");
    leaf.put("reader",reader);
    var target=(ObjectNode)leaf.get("target");
    var bindings=(ArrayNode)review.at("/configuration/semanticReferenceBindings");
    if("IDENTITY".equals(reader)) {
      target.put("role","CONCEPT").put("propertyIri","http://purl.org/dc/terms/identifier");
      leaf.putObject("nativeList").put("kind","LIST");
      bindings.remove(1);
    } else if("VALUE_MAP_V1".equals(reader)) {
      var map=r.at("/evidence/manifest/valueMaps/0");
      ((ArrayNode)model.at("/plan/valueMaps")).add(map);
      leaf.set("valueMapRef",map.get("valueMapRef"));
      target.put("role","CONCEPT").put("propertyIri","urn:fixture:prisma:tono");
      var term=(ObjectNode)bindings.get(1);
      term.set("semanticId",target.get("propertyIri"));
      for(String id:List.of("blu","mappa","rosso")) {
        boolean definition=id.equals("mappa");
        bindings.add(term.deepCopy().put("semanticId","urn:fixture:toni:"+id)
            .put("artifactType",definition?"VALUE_MAP":"CONCEPT")
            .put("revisionId",definition?map.get("revisionId").asText():"10000000-0000-4000-8000-00000000001"+bindings.size()));
      }
    }
    ((ObjectNode)model.get("result")).set("binding",RowModel.binding(model));
    var basis=RowDraft.basis(model);
    assertThat(RowDraft.first(UUID.fromString(model.get("analysisId").asText()),pin,source,basis,null,true)).isEqualTo(basis);
    var terms=new RowCsvTerms(model,pin,true);
    var reply=terms.request();
    assertThat(RowModel.strings(reply.get("terms"))).doesNotContain(RowV2.DATASET,RowV2.LIST_IDENTIFIER,"id_sede");
    reply.set("terms",bindings);
    review.set("configuration",terms.configuration(reply));
    var check=compile(v,r);
    var pub=check.get("publication");
    var udp=pub.at("/extractionProfile/runtime/udp");
    assertThat(check.at("/mapping/include/0")).isEqualTo(model.at("/plan/leaves/0"));
    assertThat(udp.at("/materialization/properties").size()).isOne();
    assertThat(udp.at("/materialization/properties/0/datatype").asText()).isEqualTo("http://www.w3.org/2001/XMLSchema#"+type);
    assertThat(udp.at("/materialization/properties/0/accessLabel").asText()).isEqualTo("RESTRICTED");
    assertThat(pub.at("/semanticMapping/propertyMappings").size()).isOne();
    var property=pub.at("/semanticMapping/propertyMappings/0");
    assertThat(property.size()).isEqualTo(3);
    assertThat(property.get("targetPropertyIri")).isEqualTo(target.get("propertyIri"));
    assertThat(property.get("transform").asText()).isEqualTo(reader);
    if(leaf.has("valueMapRef")) {
      assertThat(check.at("/mapping/include/1/valueMapRef")).isEqualTo(leaf.get("valueMapRef"));
      assertThat(check.at("/mapping/valueMaps")).isEqualTo(model.at("/plan/valueMaps"));
      assertThat(pub.at("/semanticReferenceBindings/3/definition")).isEqualTo(model.at("/plan/valueMaps/0/definition"));
    }
  }

  @Test void proposalChecksLocalShapeThenAccessThenOrdinaryReaderBeforeSchema() throws Exception {
    var r=vector("V1").get("revision1");
    var basis=RowDraft.basis(r.get("model"));
    var key=(ObjectNode)basis.at("/plan/leaves/0");
    var field=(ObjectNode)basis.at("/plan/leaves/1");
    var analysis=UUID.fromString(basis.get("analysisId").asText());
    ThrowingCallable proposal=()->RowDraft.first(analysis,r.at("/reviewInput/pin"),basis.get("source"),basis,null,true);
    key.put("reader","UNKNOWN_V1");
    field.put("reader","UNKNOWN_V1").put("dataAccessLabel","OPEN");
    assertThatThrownBy(proposal).hasMessage(RowLocalKey.INVALID);
    key.put("reader","IDENTITY");
    assertThatThrownBy(proposal).isInstanceOf(SecurityException.class);
    field.put("dataAccessLabel","RESTRICTED");
    assertThatThrownBy(proposal).hasMessage("CSV_NATIVE_READER");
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

  @Test void localKeyUniquenessSpansIncludedGroups() throws Exception {
    var v=vector("V1");
    var model=RowDraft.basis(v.at("/revision1/model"));
    var columns=RowCsvFiles.columns(model,v.path("csv").asText().getBytes(StandardCharsets.UTF_8));
    ((ArrayNode)columns.get("id_sede")).set(1,TextNode.valueOf("007"));
    var groups=(ArrayNode)model.at("/plan/groups");
    var second=((ObjectNode)groups.get(0)).deepCopy().put("id","second");
    second.withArray("when").addObject().put("field","titolo").putArray("in").add("Due");
    groups.add(second);
    assertThat(RowCsvFiles.outcome(RowCsvFiles.judged(model,columns)))
        .containsExactly("!KEY_REPEATED","!KEY_REPEATED");
    ((ArrayNode)columns.get("id_sede")).set(1,NullNode.instance);
    assertThat(RowCsvFiles.outcome(RowCsvFiles.judged(model,columns)).get(1)).isEqualTo("!KEY_MISSING");
    second.put("action","EXCLUDE").remove(List.of("key","classIri","scope"));
    RowCsvFiles.keys(model,columns,true);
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
          if ("KEY_NOT_MINIMAL".equals(code)) assertThatThrownBy(()->RowCsvFiles.keys(model,columns,true)).hasMessage("KEY_UNIQUENESS_OR_MINIMALITY");
          else assertThat(RowCsvFiles.outcome(RowCsvFiles.judged(model,columns)))
              .contains(m.path("id").asText().equals("trim-duplicate")?"!KEY_REPEATED":"!KEY_MISSING");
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
