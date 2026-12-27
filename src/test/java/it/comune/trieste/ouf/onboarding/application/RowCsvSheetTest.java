package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class RowCsvSheetTest {
  private final JsonNode vector;

  RowCsvSheetTest() throws Exception { vector=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json"))); }

  private ObjectNode basis(String csv,String... key) {
    ObjectNode basis=vector.at("/rounds/0/proposal/basis").deepCopy();
    basis.set("source",RowCsv.source("fixture",vector.at("/pin/unitProfileRef"),"projection-1",";",csv.getBytes(StandardCharsets.UTF_8)));
    var leaves=((ObjectNode)basis.get("plan")).putArray("leaves");
    for (var name:basis.at("/source/projection/header")) {
      ObjectNode leaf=vector.at("/rounds/0/proposal/basis/plan/leaves/0").deepCopy();
      leaf.set("field",name);
      leaves.add(leaf);
    }
    var group=(ObjectNode)basis.at("/plan/groups/0");
    group.remove("key");
    for (var name:key) group.withArray("key").add(name);
    return basis;
  }

  private static RowCsvSheet sheet(ObjectNode basis,String csv,RowCsvChoices choices) {
    return new RowCsvSheet(basis,csv.getBytes(StandardCharsets.UTF_8),choices);
  }

  private static JsonNode group(JsonNode view,String code) {
    for (var group:view.get("groups")) if (code.equals(group.path("code").textValue())) return group;
    throw new AssertionError(code);
  }

  /** A file with every reason together. The empty line has a number, as in a spreadsheet, but it is not a row. */
  private static final String FILE="""
      codice;nome;tipo
      A1;Uno;x
      A2;Due;x

      A3;Tre
      codice;nome;tipo
      Nota;;x
      E1;Escluso;fuori
      ;Senza;x
      A4;Quattro;x
      A4;Altro;x
      A5;"Su due
      righe";x
      A5;"Su due
      righe";x
      A6;Sei;x
      """;

  private ObjectNode all() {
    var basis=basis(FILE,"codice");
    var groups=((ObjectNode)basis.get("plan")).withArray("groups");
    var out=groups.addObject().put("id","out").put("action","EXCLUDE").put("reason","Fuori servizio");
    out.putArray("when").addObject().put("field","tipo").putArray("in").add("fuori");
    return basis;
  }

  @Test void everyRowHasOnePlaceAndItsNumberInTheFile() {
    var choices=new RowCsvChoices(new TreeSet<>(List.of(4)),Set.of(List.of("codice")));
    var view=sheet(all(),FILE,choices).view();
    assertThat(List.of(view.get("rows").asInt(),view.get("entered").asInt(),view.get("held").asInt(),view.get("excluded").asInt()))
        .isEqualTo(List.of(12,4,5,1));
    int listed=0;
    for (var group:view.get("groups")) {
      listed+=group.get("count").asInt();
      int inside=0;
      for (var range:group.get("ranges")) inside+=range.get(1).asInt()-range.get(0).asInt()+1;
      assertThat(inside).isEqualTo(group.get("count").asInt());
    }
    assertThat(listed+view.get("entered").asInt()).isEqualTo(12);
    var twice=group(view,"!KEY_REPEATED");
    assertThat(twice.get("held").asBoolean()).isTrue();
    assertThat(twice.at("/shown/0/line").asInt()).isEqualTo(10);
    assertThat(twice.at("/shown/0/reason").asText()).isEqualTo("Stesso codice della riga 11");
    // A cell on two lines is one row, as in a spreadsheet.
    var copy=group(view,"!IDENTICAL_COPY");
    assertThat(copy.at("/shown/0/line").asInt()).isEqualTo(13);
    assertThat(copy.at("/shown/0/reason").asText()).isEqualTo("Copia identica della riga 12, già inclusa");
    var short_=group(view,"!COLUMN_COUNT");
    assertThat(short_.at("/shown/0/line").asInt()).isEqualTo(5);
    assertThat(short_.at("/shown/0/cells")).isEqualTo(JSON.valueToTree(List.of("A3","Tre")));
    assertThat(short_.get("removable").asBoolean()).isFalse();
    assertThat(group(view,"!NOT_A_RECORD").at("/shown/0/line").asInt()).isEqualTo(7);
    assertThat(view.at("/groups/"+(view.get("groups").size()-1)+"/text").asText()).isEqualTo("Esclusa da una regola: Fuori servizio");
    assertThat(view.at("/questions/0/guaranteed").asBoolean()).isTrue();
    assertThat(view.at("/questions/0/examples/0")).isEqualTo(JSON.valueToTree(List.of(12,13)));
    assertThat(view.at("/choices/notRecords")).isEqualTo(JSON.valueToTree(List.of(List.of(4,4))));
    assertThat(view.at("/entering/first/3/line").asInt()).isEqualTo(14);
    assertThat(view.at("/entering/last")).isEmpty();
  }

  @Test void identicalRowsAreOneQuestionForEachKeyAndOnlyThem() {
    var csv="codice;nome\nA1;x\nA1;x\nA2;y\nA2;y\nA3;z\nA3;altro\n";
    var view=sheet(basis(csv,"codice"),csv,RowCsvChoices.NONE).view();
    assertThat(view.get("questions")).hasSize(1);
    assertThat(view.at("/questions/0/sets").asInt()).isEqualTo(2);
    assertThat(view.at("/questions/0/rows").asInt()).isEqualTo(4);
    assertThat(view.at("/questions/0/guaranteed").asBoolean()).isFalse();
    var different="codice;nome\nA1;x\nA1;y\nA2;y\n";
    assertThat(sheet(basis(different,"codice"),different,RowCsvChoices.NONE).view().get("questions")).isEmpty();
  }

  @Test void aKeyOfTwoColumnsSaysWhatItsBestColumnWouldRepeat() {
    var csv="sede;piano;nome\nA;1;a\nA;2;b\nB;1;c\nC;3;d\nD;3;e\n";
    var view=sheet(basis(csv,"sede","piano"),csv,RowCsvChoices.NONE).view();
    assertThat(view.at("/spread/0/column").asText()).isEqualTo("sede");
    assertThat(view.at("/spread/0/rows").asInt()).isEqualTo(2);
    assertThat(sheet(basis(csv,"nome"),csv,RowCsvChoices.NONE).view().get("spread")).isEmpty();
  }

  @Test void aRowIsFoundByItsNumberWhateverItsOutcome() {
    var bytes=FILE.getBytes(StandardCharsets.UTF_8);
    var basis=all();
    var sheet=sheet(basis,FILE,RowCsvChoices.NONE);
    assertThat(sheet.at(14,basis.get("source"),bytes).get("cells").get(0).asText()).isEqualTo("A6");
    assertThat(sheet.at(14,basis.get("source"),bytes).get("reason").isNull()).isTrue();
    assertThat(sheet.at(9,basis.get("source"),bytes).get("reason").asText()).isEqualTo("Manca il codice che la identifica");
    for (int none:List.of(1,4,15)) assertThat(sheet.at(none,basis.get("source"),bytes)).isNull();
  }

  /** One refused position would lose every other choice of the command. */
  @Test void everyRowOfferedAsNoDataIsAccepted() {
    var bytes=FILE.getBytes(StandardCharsets.UTF_8);
    var basis=all();
    var sheet=sheet(basis,FILE,RowCsvChoices.NONE);
    var offered=new TreeSet<Integer>();
    var refused=new TreeSet<Integer>();
    for (int line=2;line<=14;line++) {
      var item=sheet.at(line,basis.get("source"),bytes);
      if (item==null) continue;
      if (item.get("removable").asBoolean()) offered.add(item.get("row").asInt());
      else if (!item.get("reason").asText().startsWith("Esclusa")) refused.add(item.get("row").asInt());
    }
    assertThat(sheet(basis,FILE,new RowCsvChoices(offered,Set.of())).view().at("/codes/!NOT_A_RECORD").asInt()).isEqualTo(offered.size());
    assertThat(refused).containsExactly(2,3); // The short row and the repeated header.
    for (int row:refused) assertThatThrownBy(()->sheet(basis,FILE,new RowCsvChoices(new TreeSet<>(List.of(row)),Set.of())))
        .hasMessage(RowCsvChoices.INVALID);
  }

  @Test void theListHasEveryRowOutWithItsCells() {
    var sheet=sheet(all(),FILE,RowCsvChoices.NONE);
    var list=new String(sheet.list(all().get("source"),FILE.getBytes(StandardCharsets.UTF_8)),StandardCharsets.UTF_8);
    assertThat(list).startsWith("\uFEFFRiga nel file;In quarantena;Motivo;Righe collegate;codice;nome;tipo\r\n")
        .contains("5;sì;Numero di celle diverso dall’intestazione;;A3;Tre\r\n")
        .contains("8;no;Esclusa da una regola: Fuori servizio;;E1;Escluso;fuori\r\n")
        .contains("10;sì;Stesso codice della riga 11;11;A4;Quattro;x\r\n").contains("\"Su due\nrighe\"").doesNotContain("Sei");
    assertThat(sheet.view().get("rows").asInt()-sheet.view().get("entered").asInt())
        .isEqualTo((int)list.lines().filter(line->line.matches("[0-9]+;(sì|no);.*")).count());
  }

  @Test void aLongReasonAndALongCellAreShortened() {
    var csv=new StringBuilder("codice;nome\n");
    for (int i=0;i<30;i++) csv.append("A;").append(i==0?"è".repeat(300):"n"+i).append('\n');
    csv.append("B;ultimo\n");
    var view=sheet(basis(csv.toString(),"codice"),csv.toString(),RowCsvChoices.NONE).view();
    var group=group(view,"!KEY_REPEATED");
    assertThat(group.get("count").asInt()).isEqualTo(30);
    assertThat(group.get("shown")).hasSize(RowCsvSheet.SHOWN);
    assertThat(group.at("/shown/0/reason").asText()).isEqualTo("Stesso codice delle righe 3, 4, 5, 6, 7, 8, 9, 10, 11, 12 e di altre 19");
    assertThat(group.at("/shown/0/cells/1").asText()).hasSize(RowCsvSheet.TEXT+1).endsWith("…");
  }

  @Test void aSpreadsheetNeverRunsACell() {
    for (var cell:List.of("=1+1","@x","+a","-2+cmd","\t=1","\n=1","\uFF1D1+1","\uFF20x","\uFF0Ba","\uFF0Da")) assertThat(RowCsvSheet.harmless(cell)).isEqualTo("'"+cell);
    for (var cell:List.of("","-5,20","+39 040 123","testo","a=b")) assertThat(RowCsvSheet.harmless(cell)).isEqualTo(cell);
  }

  /** The numbers of the page, of the approval and of the list are the same, also when one row in five stays out. */
  @Test void aHundredThousandRowsWithTwentyThousandOutHaveTheSameNumbersEverywhere() {
    var csv=new StringBuilder("codice;nome;tipo\n");
    for (int i=0;i<100_000;i++) csv.append(i%5==0?"A"+i/10:"B"+i).append(";=HYPERLINK(").append(i%10).append(");x\n");
    var text=csv.toString();
    var bytes=text.getBytes(StandardCharsets.UTF_8);
    var basis=basis(text,"codice");
    long from=System.nanoTime();
    var sheet=sheet(basis,text,RowCsvChoices.NONE);
    var list=new String(sheet.list(basis.get("source"),bytes),StandardCharsets.UTF_8);
    long took=(System.nanoTime()-from)/1_000_000;
    var view=sheet.view();
    var counts=RowCsvRows.counts(basis.get("plan"),RowCsv.freeze(basis,bytes,RowCsvChoices.NONE).asset().get("rowGroups"));
    assertThat(List.of(counts.rows(),counts.entered(),counts.held())).isEqualTo(List.of(100_000,80_000,20_000));
    assertThat(List.of(view.get("rows").asInt(),view.get("entered").asInt(),view.get("held").asInt(),view.at("/groups/0/count").asInt()))
        .isEqualTo(List.of(100_000,80_000,20_000,20_000));
    assertThat(list.lines().count()).isEqualTo(20_001);
    assertThat(list).contains(";'=HYPERLINK(").doesNotContain(";=HYPERLINK(");
    assertThat(took).as("ms, page of "+view.toString().length()+" characters").isLessThan(20_000);
    System.out.println("ROWS_100K ms="+took+" page="+view.toString().length()+" list="+list.length()+" kept="+sheet.bytes());
  }

  /** Semantic counts the rows out among the empty cells: they are nobody's missing value. */
  @Test void theCountsOfAVocabularyAreAboutTheRowsThatEnter() {
    var summary=(ObjectNode)parse("""
        {"rows":{"total":301,"positive":280,"negative":0,"doubt":10,"missing":11},
         "distinct":{"total":8,"positive":6,"negative":0,"doubt":1,"missing":1}}
        """.getBytes(StandardCharsets.UTF_8));
    CodelistCsvV2.describe(summary.put("contract","ouf.codelist.summary.v3"));
    assertThat(summary.path("explanation").asText()).endsWith("Mancanti: 11.");
    var one=summary.deepCopy();
    RowCsvRows.onlyEntering(one,8,JSON.createObjectNode().put("category","missing").put("frequency",3));
    assertThat(List.of(one.at("/rows/total").asInt(),one.at("/rows/missing").asInt(),one.at("/distinct/total").asInt()))
        .isEqualTo(List.of(293,3,8));
    // The sentences for the agent say the same.
    assertThat(one.path("meaning").asText()).isEqualTo("Righe esaminate: 293.");
    assertThat(one.path("explanation").asText()).isEqualTo("Abbinamenti: 280. Senza corrispondenza: 0. Dubbi: 10. Mancanti: 3.");
    RowCsvRows.onlyEntering(summary,11,JSON.createObjectNode().put("category","missing").put("frequency",0));
    assertThat(List.of(summary.at("/rows/total").asInt(),summary.at("/rows/missing").asInt(),
        summary.at("/distinct/total").asInt(),summary.at("/distinct/missing").asInt())).isEqualTo(List.of(290,0,7,0));
    assertThat(summary.path("route").asText()).isEqualTo("Valori distinti esaminati: 7.");
    assertThat(summary.path("explanation").asText()).endsWith("Mancanti: 0.");
  }
}
