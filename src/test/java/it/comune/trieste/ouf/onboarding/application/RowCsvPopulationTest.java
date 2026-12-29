package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

class RowCsvPopulationTest {
  private static final Path VECTORS=Path.of("contracts/ouf.csv-key.v1/vectors.json");

  @Test void identicalBytesAcrossModules() throws Exception {
    assertThat(RowCsv.digest(Files.readAllBytes(VECTORS)))
        .isEqualTo("sha256:f76a0d923ab4c401f174d0511732a0878a55acd9ea479436b7047490d0799efd");
  }

  private static JsonNode vectorsFile() throws Exception { return parse(Files.readAllBytes(VECTORS)); }

  static Stream<Arguments> vectors() throws Exception {
    var doc=vectorsFile();
    return StreamSupport.stream(doc.required("cases").spliterator(),false)
        .map(c->Arguments.of(c.required("id").asText(),doc.path("plans").required(c.required("plan").asText()),doc.at("/conventions/header"),c));
  }

  static ObjectNode basis(JsonNode plan,byte[] bytes) {
    var pin=JSON.createObjectNode().put("profileId",UUID.randomUUID().toString()).put("profileVersion",1)
        .put("unitRef","table:0").put("schemaHash","sha256:"+"a".repeat(64));
    var basis=JSON.createObjectNode().put("contract",RowV2.CONTRACT).put("revision",plan.has("change")?2:1);
    basis.set("source",RowCsv.source("fixture",pin,"1",";",bytes));
    basis.set("plan",plan);
    var evidence=basis.putArray("evidence");
    evidence.addObject().put("id","file").put("kind","OBSERVED").put("ref","table:0").put("detail",RowCsv.digest(bytes));
    evidence.addObject().put("id","attestation").put("kind","ATTESTED").put("ref","scope").put("detail","fixture");
    return basis;
  }

  @ParameterizedTest(name="{0}") @MethodSource("vectors")
  void population(String id,JsonNode plan,JsonNode header,JsonNode input) {
    var names=StreamSupport.stream(header.spliterator(),false).map(JsonNode::asText).toList();
    var csv=new StringBuilder(String.join(";",names)).append('\n');
    for (var row:input.required("rows")) {
      for (int i=0;i<header.size();i++) {
        if (i>0) csv.append(';');
        csv.append(row.path(i).asText(""));
      }
      csv.append('\n');
    }
    var bytes=csv.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var basis=basis(plan,bytes);
    RowV2.csvAccess(basis,false);
    var keys=RowCsvChoices.keys(basis).stream().flatMap(List::stream).collect(Collectors.toSet());
    for (var leaf:plan.path("leaves")) {
      var role=leaf.at("/target/role").asText();
      assertThat(Set.of("IDENTITY","LOCAL_KEY").contains(role)).isEqualTo(keys.contains(leaf.get("field").asText()));
      if (RowLocalKey.technical(leaf)) RowSchema.localLeaf(leaf);
    }
    var removed=new TreeSet<Integer>();
    input.path("notRecords").forEach(i->removed.add(i.intValue()));
    var frozen=RowCsv.freeze(basis,bytes,new RowCsvChoices(removed,Set.of()));
    var expected=input.required("expect");
    var outcome=RowCsvFiles.outcome(frozen);
    var held=JSON.createArrayNode();
    for (int i=0;i<outcome.size();i++) {
      var code=RowCsvRows.Code.of(outcome.get(i));
      if (code!=null && code.held) held.add(i);
      if (removed.contains(i)) assertThat(code).isEqualTo(RowCsvRows.Code.NOT_A_RECORD);
    }
    assertThat(held).isEqualTo(expected.required("held"));
    var reading=new RowCsvReading(frozen,bytes.length,true);
    var page=RowCsv.page(basis,reading,hash(basis.get("source")),0,512,65536);
    assertThat(page.path("notRecords")).isEqualTo(JSON.valueToTree(removed));
    assertThat(page.get("columns")).isEqualTo(frozen.columns());
    for (var read:List.of(frozen,reading.frozen())) {
      var failure=catchThrowableOfType(IllegalArgumentException.class,()->{
        RowSchema.csvPlan(basis,true);
        RowCsv.keys(basis,read,true);
      });
      String code=failure==null?null:failure.getMessage();
      if (RowCsvRows.REDUNDANT.equals(code)) code="KEY_NOT_MINIMAL";
      // The historical key-only plans have no projected links. A missing target no longer rejects the file.
      if ("RECORD_REFERENCE_UNRESOLVED".equals(expected.path("code").asText())) {
        assertThat(failure).isNull();
        assertThat(read.issues()).isEmpty();
        assertThat(read.counts(plan,false).has("relations")).isFalse();
        continue;
      }
      boolean all="NO_RECORD_GROUP".equals(code);
      assertThat(code).isEqualTo(expected.required("code").textValue());
      assertThat(code==null?"PASS":all?"HELD":"REJECT").isEqualTo(expected.required("outcome").asText());
      var issues=read.issues().isEmpty() && failure!=null && !all?List.of(code):read.issues();
      assertThat(JSON.<JsonNode>valueToTree(issues)).isEqualTo(expected.required("issues"));
    }
    // Exercise the same shared inputs with live projections, as in the bundle sent to Ingestion.
    int relations=switch (id) {
      case "missing-destination","wrong-group-destination","not-data-no-allowance",
          "optional-reference-empty","held-destination" -> 1;
      case "missing-across-steps","missing-across-groups","incomplete-destination","missing-twice" -> 2;
      case "normalized-destination","optional-reference" -> 0;
      default -> -1;
    };
    if (relations>=0) {
      var projected=basis.deepCopy();
      var leaves=RowModel.index(projected.at("/plan/leaves"),"field");
      for (var node:projected.at("/plan/nodes")) {
        var field=node.at("/path/0/key/0").asText();
        ((ObjectNode)leaves.get(field).get("target")).set("node",node.get("id"));
      }
      var file=RowCsv.freeze(projected,bytes,new RowCsvChoices(removed,Set.of()));
      RowCsv.keys(projected,file,true);
      assertThat(RowCsvFiles.outcome(file)).isEqualTo(outcome);
      assertThat(file.counts(projected.get("plan"),false).requiredAt("/relations/held").intValue()).isEqualTo(relations);
    }
  }

  @Test @Timeout(60)
  void collidingIntegerPairs() throws Exception {
    ObjectNode plan=vectorsFile().at("/plans/removable").deepCopy();
    var groups=plan.putArray("groups");
    for (int i=0;i<100;i++) {
      var group=groups.addObject().put("id","g"+i).put("action","INCLUDE").put("reason","fixture")
          .put("scope","S").put("classIri","urn:class:g"+i);
      group.putArray("when").addObject().put("field","G").putArray("in").add("g"+i);
      group.putArray("key").add("X").add("Y");
    }
    var leaves=(ArrayNode)plan.get("leaves");
    var extra=leaves.remove(3);
    for (int i:List.of(1,2)) ((ObjectNode)leaves.get(i)).put("reader","INTEGER_V1");
    for (int n=12500;n<=100_000;n*=2) {
      time(plan,n,false);
      time(plan,n,true);
    }
    leaves.add(extra);
    time(plan,100_000,true);
  }

  private static void time(ObjectNode plan,int n,boolean collide) {
    boolean extra=plan.path("leaves").size()==4;
    var csv=new StringBuilder(extra?"G;X;Y;Z\n":"G;X;Y\n");
    for (int i=0;i<n;i++) {
      int k=i%(n-500);
      csv.append('g').append(i<n-500?k%100:(k+1)%100).append(';').append(k).append(';')
          .append((collide?31:1)*(n-k));
      if (extra) csv.append(';').append(i);
      csv.append('\n');
    }
    var bytes=csv.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var basis=basis(plan,bytes);
    RowSchema.csvPlan(basis,true);
    var memory=java.lang.management.ManagementFactory.getMemoryMXBean();
    var peak=new java.util.concurrent.atomic.AtomicLong();
    Runnable sample=()->peak.accumulateAndGet(memory.getHeapMemoryUsage().getUsed(),Math::max);
    var rows=new RowCsvRows[1];
    List<RowCsvRows.Better> suggestions;
    ObjectNode outcome;
    long elapsed;
    try (var sampler=java.util.concurrent.Executors.newSingleThreadScheduledExecutor()) {
      var task=sampler.scheduleAtFixedRate(sample,0,5,java.util.concurrent.TimeUnit.MILLISECONDS);
      long start=System.nanoTime();
      var reading=RowCsvReading.of(basis,bytes,RowCsvChoices.NONE,null,null,read->rows[0]=read);
      suggestions=rows[0].better();
      outcome=suggestions.isEmpty()?RowCsvRowOutcome.of(plan,rows[0])
          :RowCsvRowOutcome.of(RowCsvRows.counts(plan,rows[0].outcome()),
              suggestions.stream().map(RowCsvRows.Better::question).toList(),suggestions.size());
      RowCsv.keys(basis,reading.frozen(),true);
      elapsed=(System.nanoTime()-start)/1_000_000;
      sample.run();
      task.cancel(false);
    }
    System.out.printf("KEY_TIMING rows=%d collisions=%s suggestions=%d ms=%d heapMiB=%d%n",
        n,collide,suggestions.size(),elapsed,peak.get()>>20);
    assertThat(outcome.get("held").asInt()).isEqualTo(1000);
    assertThat(rows[0].related().get(0)).containsExactly(0,n-500);
    if (extra) {
      // Ten rows of the changed group and their ten counterparts are released.
      var changed=plan.deepCopy();
      ((ObjectNode)changed.at("/groups/0")).putArray("key").add("Z");
      ((ObjectNode)changed.at("/leaves/3/target")).put("role","IDENTITY");
      var alternative=basis(changed,bytes);
      var actual=RowCsv.freeze(alternative,bytes,RowCsvChoices.NONE);
      RowCsv.keys(alternative,actual,true);
      int entered=RowCsvRows.counts(changed,actual.rows().outcome()).entered();
      assertThat(entered).isEqualTo(n-980);
      assertThat(suggestions).hasSize(100).allSatisfy(s->{
        assertThat(s.question().alternative()).isEqualTo("Z");
        assertThat(s.question().no().entered()).isEqualTo(entered);
      });
    } else assertThat(suggestions).isEmpty();
    if (n==100_000) assertThat(elapsed).isLessThan(5000);
  }
}
