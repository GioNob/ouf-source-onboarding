package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.onboarding.application.RowCsvCapacity.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RowCsvCapacityTest {
  private static final Limits TODAY=new Limits(10_000,33_554_432,67_108_864);

  private static ObjectNode fixture(String name) throws Exception {
    return parse(Files.readAllBytes(Path.of("src/test/resources/csv-agreement-v3/"+name+".json")));
  }

  /** The same rows again and again, as in a longer file. */
  private static Size size(ObjectNode model,String csv,int times) {
    var once=RowCsvFiles.freeze(model,csv.getBytes(StandardCharsets.UTF_8));
    var columns=JSON.createObjectNode();
    var asset=JSON.createObjectNode();
    var groups=asset.putArray("rowGroups");
    for (int i=0;i<times;i++) {
      for (var column:once.columns().properties()) columns.withArray(column.getKey()).addAll((ArrayNode)column.getValue());
      groups.addAll((ArrayNode)once.asset().get("rowGroups"));
    }
    return RowCsvCapacity.measure(model,new RowCsv.Frozen(columns,asset,true));
  }

  // Deliveries that Ingestion really made for these ten rows, then the bytes of a complete lot of a hundred.
  @ParameterizedTest
  @CsvSource(textBlock="""
      alone, 18, 857875, 503882
      alone-joint, 18, 858480, 503902
      dated, 10, 633977, 331870
      dated-dmy, 10, 678311, 336110
      excluded, 10, 600319, 322680
      joint, 10, 606524, 326720
      keyed, 18, 894384, 521272
      linked, 18, 892471, 521272
      local-alone, 18, 853427, 500542
      local-dated, 10, 629097, 328600
      local-joint, 18, 888743, 518682
      local-key, 10, 600319, 322680
      local-linked, 18, 979592, 530922
      local-nested, 35, 1539887, 925985
      local-proved, 18, 932023, 523962
      local-shared-vocabulary, 20, 1131063, 645350
      local-typed, 10, 692320, 335600
      nested, 35, 1452766, 916335
      open-linked, 18, 891396, 520192
      open-local-nested, 35, 1454568, 919715
      open-shared-vocabulary, 20, 1134746, 647420
      remote, 19, 913608, 534681
      shared-text, 19, 940166, 544651
      shared-vocabulary, 20, 1135943, 648620
      two-vocabularies, 10, 776631, 401850
      typed, 10, 697220, 338880
      typed-dirty, 10, 689515, 334020
      vocabulary, 10, 605199, 325950
      """)
  void theCountIsTheOneOfTheRealLot(String name,int elements,long state,long delivery) throws Exception {
    var fixture=fixture(name);
    var model=fixture.withObject("/candidate/evidence/model");
    var load=size(model,fixture.get("csv").asText(),1).load();
    // An empty cell read together with another column may still have a meaning: only the vocabulary knows.
    boolean joint=Set.of("alone-joint","local-alone").contains(name);
    assertThat(load.elements()).isEqualTo(elements+(joint?1:0));
    var hundred=size(model,fixture.get("csv").asText(),10).load();
    assertThat((double)hundred.stateBytes()/state).isBetween(1.0,1.2);
    assertThat((double)hundred.deliveryBytes()/delivery).isBetween(1.0,1.2);
  }

  private static ObjectNode nested() throws Exception { return fixture("nested"); }

  @Test void rowsLeftOutCreateNothing() throws Exception {
    var fixture=nested();
    var model=fixture.withObject("/candidate/evidence/model");
    var all=size(model,fixture.get("csv").asText(),1);
    var plan=model.withObject("/plan");
    ObjectNode skipped=plan.at("/groups/0").deepCopy();
    skipped.put("id","fuori").put("action","EXCLUDE").putArray("when").addObject().put("field","sede").putArray("in").add("Nord");
    skipped.remove("key");
    plan.withArray("groups").add(skipped);
    var some=size(model,fixture.get("csv").asText(),1);
    assertThat(some.fileRows()).isEqualTo(10);
    assertThat(some.includedRows()).isEqualTo(7);
    assertThat(some.load().elements()).isLessThan(all.load().elements());
    assertThat(some.load().stateBytes()).isLessThan(all.load().stateBytes());
    // The column that tells the groups apart cannot be left out.
    assertThat(RowCsvCapacity.linked(model)).doesNotContain("sede").contains("voce");
  }

  @Test void withoutTheLinkedColumnsOnlyTheRowsRemain() throws Exception {
    var fixture=nested();
    var model=fixture.withObject("/candidate/evidence/model");
    var size=size(model,fixture.get("csv").asText(),1);
    assertThat(RowCsvCapacity.linked(model)).containsExactly("sede","voce");
    assertThat(size.load().elements()).isEqualTo(35);
    assertThat(size.own().elements()).isEqualTo(10);
    assertThat(size.own().stateBytes()).isLessThan(size.load().stateBytes());
  }

  @Test void theReasonGivesTheNumbersAndWhatToDo() throws Exception {
    var fixture=nested();
    var model=fixture.withObject("/candidate/evidence/model");
    var size=size(model,fixture.get("csv").asText(),400);
    var excess=RowCsvCapacity.check(model,size,TODAY).orElseThrow();
    assertThat(excess.fileRows()).isEqualTo(4000);
    assertThat(excess.elements()).isEqualTo(14_000);
    assertThat(excess.maximum()).isBetween(6_000L,10_000L);
    assertThat(excess.message()).startsWith("Il file ha 4.000 righe e il caricamento creerebbe 14.000 elementi fra righe e oggetti collegati. ")
        .contains("di circa ","dividi il file in parti di circa ","oppure escludi le colonne che creano oggetti collegati.")
        .doesNotContain("sede","voce").hasSizeLessThanOrEqualTo(400);
    assertThat(excess.card(model)).containsEntry("linkedColumns",List.of(1,2)).containsEntry("linkedEnough",true);
    // A part as long as suggested does load.
    int part=excess.partRows();
    assertThat(part).isLessThan(4000);
    assertThat(RowCsvCapacity.check(model,size(model,fixture.get("csv").asText(),(part+9)/10),TODAY)).isEmpty();
  }

  @Test void theCountAloneIsExact() throws Exception {
    var fixture=nested();
    var model=fixture.withObject("/candidate/evidence/model");
    var size=size(model,fixture.get("csv").asText(),1);
    assertThat(RowCsvCapacity.check(model,size,new Limits(35,33_554_432,67_108_864))).isEmpty();
    var one=RowCsvCapacity.check(model,size,new Limits(34,33_554_432,67_108_864)).orElseThrow();
    assertThat(one.message()).contains("creerebbe 35 elementi fra righe e oggetti collegati. Il massimo per un caricamento è di 34, ");
    var rowsToo=RowCsvCapacity.check(model,size,new Limits(9,33_554_432,67_108_864)).orElseThrow();
    assertThat(rowsToo.linkedEnough()).isFalse();
    assertThat(rowsToo.message()).contains("da solo non basta");
  }

  @Test void deliveriesInGroupsStopOnlyForTheirNumber() throws Exception {
    var fixture=nested();
    var model=fixture.withObject("/candidate/evidence/model");
    var size=size(model,fixture.get("csv").asText(),400);
    assertThat(RowCsvCapacity.check(model,size,new Limits(14_000,33_554_432,67_108_864))).isPresent();
    assertThat(RowCsvCapacity.check(model,size,Limits.bulk(14_000))).isEmpty();
    var excess=RowCsvCapacity.check(model,size,Limits.bulk(13_999)).orElseThrow();
    assertThat(excess.message()).contains("creerebbe 14.000 elementi","Il massimo per un caricamento è di 13.999, ","in parti di circa 3.500 righe");
    assertThat(excess.estimated()).isFalse();
  }

  @ParameterizedTest @CsvSource({"33554432,1000","1000,67108864"})
  void eachMeasureInBytesStopsTheLoading(long state,long delivery) throws Exception {
    var fixture=fixture("excluded");
    var model=fixture.withObject("/candidate/evidence/model");
    var size=size(model,fixture.get("csv").asText(),1);
    var excess=RowCsvCapacity.check(model,size,new Limits(10_000,state,delivery)).orElseThrow();
    assertThat(excess.estimated()).isTrue();
    assertThat(excess.message()).doesNotContain("oggetti collegati");
  }

  @Test void limitsArePositive() {
    assertThatThrownBy(()->new Limits(0,1,1)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(()->new Limits(1,0,1)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(()->new Limits(1,1,-1)).isInstanceOf(IllegalArgumentException.class);
  }
}
