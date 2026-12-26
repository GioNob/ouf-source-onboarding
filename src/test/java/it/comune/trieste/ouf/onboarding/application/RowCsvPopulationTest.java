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
        .isEqualTo("sha256:93ccaf21e37474352a633c13db81f48a6a5604b6c9e12b03e50001d3b8c750fd");
  }

  static Stream<Arguments> vectors() throws Exception {
    var doc=parse(Files.readAllBytes(VECTORS));
    return StreamSupport.stream(doc.required("cases").spliterator(),false)
        .map(c->Arguments.of(c.required("id").asText(),doc.at("/conventions/header"),c));
  }

  private static ObjectNode basis(JsonNode fields,JsonNode input) {
    var basis=JSON.createObjectNode().put("contract",RowV2.CONTRACT);
    basis.putObject("source").put("mode","CSV");
    var plan=basis.putObject("plan");
    plan.putObject("roots").put("record","urn:record");
    var leaves=plan.putArray("leaves");
    var groups=plan.putArray("groups");
    var technical=RowModel.strings(input.path("technical"));
    for (var field:fields) {
      var name=field.asText();
      var leaf=leaves.addObject().put("field",name).put("action","INCLUDE")
          .put("reader",input.path("readers").path(name).asText("IDENTITY"));
      var target=leaf.putObject("target").put("node","record");
      if (technical.contains(name)) target.put("role","LOCAL_KEY");
      else target.put("role","IDENTITY").put("propertyIri","urn:field:"+name);
    }
    for (var group:input.required("groups")) {
      var id=group.get("id").asText();
      ObjectNode definition=group.deepCopy();
      definition.put("reason","fixture").put("action",group.path("action").asText("INCLUDE"));
      if (definition.has("key")) definition.put("classIri","urn:class:"+id);
      definition.putArray("when").addObject().put("field","G").putArray("in").add(id);
      groups.add(definition);
    }
    if (input.has("previousKey")) plan.putObject("change").put("previousRevision",1).set("fields",input.get("previousKey"));
    var nodes=plan.putArray("nodes");
    for (var path:input.path("paths")) {
      var steps=nodes.addObject().put("id","n"+nodes.size()).put("parent","record").putArray("path");
      for (var edge:path) {
        ObjectNode step=edge.deepCopy();
        step.put("direction",edge.path("direction").asText("FORWARD")).put("propertyIri","urn:link")
            .put("classIri",edge.has("recordGroup")?"urn:class:"+edge.get("recordGroup").asText():"urn:linked");
        steps.add(step);
      }
    }
    return basis;
  }

  @ParameterizedTest(name="{0}") @MethodSource("vectors")
  void population(String id,JsonNode fields,JsonNode input) {
    var basis=basis(fields,input);
    var columns=JSON.createObjectNode();
    for (int i=0;i<fields.size();i++) {
      var column=columns.putArray(fields.get(i).asText());
      for (var row:input.required("rows")) column.add(row.get(i));
    }
    var removed=new TreeSet<Integer>();
    input.path("notRecords").forEach(i->removed.add(i.intValue()));
    var frozen=RowCsvFiles.judged(basis,columns,new RowCsvChoices(removed,Set.of()));
    var expected=input.required("expect");
    var outcome=RowCsvFiles.outcome(frozen);
    var held=JSON.createArrayNode();
    for (int i=0;i<outcome.size();i++) {
      var code=RowCsvRows.Code.of(outcome.get(i));
      if (code!=null && code.held) held.add(i);
      if (removed.contains(i)) assertThat(code).isEqualTo(RowCsvRows.Code.NOT_A_RECORD);
    }
    assertThat(held).isEqualTo(expected.required("held"));
    var failure=catchThrowableOfType(IllegalArgumentException.class,()->RowCsv.keys(basis,frozen,false));
    var issues=JSON.createArrayNode();
    if (!frozen.issues().isEmpty()) {
      assertThat(failure).hasMessage(frozen.issues().getFirst());
      frozen.issues().forEach(issues::add);
    } else if (failure!=null && !(held.size()==outcome.size() && failure.getMessage().equals("NO_RECORD_GROUP")))
      issues.add(failure.getMessage().equals(RowCsvRows.REDUNDANT)?"KEY_NOT_MINIMAL":failure.getMessage());
    assertThat(issues).isEqualTo(expected.required("issues"));
  }

  @Test @Timeout(60)
  void collidingIntegerPairs() {
    var input=JSON.createObjectNode();
    input.putObject("readers").put("X","INTEGER_V1").put("Y","INTEGER_V1");
    var groups=input.putArray("groups");
    for (int i=0;i<100;i++) groups.addObject().put("id","g"+i).put("scope","S").putArray("key").add("X").add("Y");
    var plan=basis(JSON.createArrayNode().add("G").add("X").add("Y"),input);
    for (int n=6250;n<=100_000;n*=2) {
      long ordinary=time(plan,n,false),colliding=time(plan,n,true);
      System.out.printf("KEY_TIMING rows=%d ordinary=%d ms collisions=%d ms%n",n,ordinary,colliding);
      assertThat(colliding).isLessThan(ordinary*8+2000);
    }
  }

  private static long time(ObjectNode plan,int n,boolean collide) {
    var columns=JSON.createObjectNode();
    var g=columns.putArray("G");
    var x=columns.putArray("X");
    var y=columns.putArray("Y");
    for (int i=0;i<n;i++) {
      int k=i%(n-500);
      g.add("g"+(i<n-500?k%100:(k+1)%100));
      x.add(Integer.toString(k));
      y.add(Integer.toString((collide?31:1)*(n-k)));
    }
    long start=System.nanoTime();
    var frozen=RowCsvFiles.judged(plan,columns);
    long elapsed=(System.nanoTime()-start)/1_000_000;
    assertThat(RowCsvRows.counts(plan.get("plan"),frozen.rows().outcome()).held()).isEqualTo(1000);
    assertThat(frozen.rows().related().get(0)).containsExactly(0,n-500);
    return elapsed;
  }
}
