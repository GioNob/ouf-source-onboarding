package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

/** Rows without a code of their own (D-210). */
class RowCsvNumbersTest {
  private final JsonNode vector;

  RowCsvNumbersTest() throws Exception {
    vector=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
  }

  /** Every column of the file is a plain property of the row, and no column is its key. */
  private ObjectNode basis(String csv) {
    ObjectNode basis=vector.at("/rounds/0/proposal/basis").deepCopy();
    basis.set("source",RowCsv.source("fixture",vector.at("/pin/unitProfileRef"),"projection-1",";",csv.getBytes(StandardCharsets.UTF_8)));
    var leaves=((ObjectNode)basis.get("plan")).putArray("leaves");
    for (var name:basis.at("/source/projection/header")) {
      ObjectNode leaf=vector.at("/rounds/0/proposal/basis/plan/leaves/1").deepCopy();
      leaf.set("field",name);
      ((ObjectNode)leaf.get("target")).put("propertyIri","urn:"+leaves.size());
      leaves.add(leaf);
    }
    ((ObjectNode)basis.at("/plan/groups/0")).putArray("key");
    return basis;
  }

  private static RowCsv.Frozen read(JsonNode basis,String csv) {
    var frozen=RowCsvFiles.freeze(basis,csv.getBytes(StandardCharsets.UTF_8));
    RowCsv.keys(basis,frozen,false);
    return frozen;
  }

  private static ObjectNode facts(JsonNode basis,String csv) { return RowCsvNumbers.facts(basis,read(basis,csv).asset()); }

  @Test void everyRowEntersAlsoWhenItIsEqualToOthers() {
    String csv="luogo;tipo\nParco;Panca\nParco;Panca\nViale;Fontana\nParco;Panca\nPiazza;Panca\n";
    var basis=basis(csv);
    var frozen=read(basis,csv);
    var outcome=RowCsvRowOutcome.of(basis.get("plan"),frozen.rows());
    assertThat(List.of(outcome.get("entered").asInt(),outcome.get("identicalCopies").asInt(),outcome.get("held").asInt(),
        outcome.get("questionCount").asInt())).containsExactly(5,0,0,0);
    assertThat(RowCsvNumbers.facts(basis,frozen.asset())).isEqualTo(JSON.createObjectNode().put("equalRows",3).put("equalGroups",1)
        .set("nearest",JSON.createObjectNode().put("column","luogo").put("distinct",3L)));
  }

  @Test void aRowThatDoesNotFitTheTableWaitsAndTheOthersEnter() {
    String csv="luogo;tipo\nParco;Panca\nParco\nParco;Panca\n";
    var basis=basis(csv);
    var frozen=read(basis,csv);
    assertThat(RowCsvFiles.outcome(frozen)).containsExactly("all","!COLUMN_COUNT","all");
    assertThat(RowCsvNumbers.facts(basis,frozen.asset()).get("equalRows").asInt()).isEqualTo(2);
  }

  /** The column left out never reaches UDP: there the two rows are the same. */
  @Test void rowsThatDifferOnlyInAColumnLeftOutAreEqual() {
    String csv="luogo;nota\nParco;uno\nParco;due\nViale;tre\n";
    var basis=basis(csv);
    assertThat(facts(basis,csv).get("equalRows").asInt()).isZero();
    ((ObjectNode)basis.at("/plan/leaves/1")).put("action","EXCLUDE");
    var facts=facts(basis,csv);
    assertThat(facts.get("equalRows").asInt()).isEqualTo(2);
    // It may still be the code that the person had forgotten.
    assertThat(facts.at("/nearest/column").asText()).isEqualTo("nota");
  }

  @Test void theNearestColumnIsTheFirstWithMoreValues() {
    String csv="a;b;c\n1;x;p\n2;y;p\n3;z;p\n3;z;q\n";
    assertThat(facts(basis(csv),csv).get("nearest")).isEqualTo(JSON.createObjectNode().put("column","a").put("distinct",3L));
    String same="a;b\n1;x\n1;x\n";
    var facts=facts(basis(same),same);
    assertThat(facts.has("nearest")).isFalse();
    assertThat(facts.get("equalGroups").asInt()).isOne();
    String pairs="a\n1\n1\n2\n2\n2\n3\n";
    assertThat(facts(basis(pairs),pairs)).isEqualTo(JSON.createObjectNode().put("equalRows",5).put("equalGroups",2)
        .set("nearest",JSON.createObjectNode().put("column","a").put("distinct",3L)));
  }

  @ParameterizedTest @ValueSource(strings={"MIXED","IDENTITY","LOCAL_KEY","RECORD_GROUP","SCOPE","NO_PROPERTY"})
  void whatAnUnkeyedPlanCannotSay(String defect) {
    String csv="luogo;tipo\nParco;Panca\n";
    var basis=basis(csv);
    var plan=(ObjectNode)basis.get("plan");
    var group=(ObjectNode)plan.at("/groups/0");
    var leaf=(ObjectNode)plan.at("/leaves/0/target");
    switch (defect) {
      case "MIXED" -> {
        ObjectNode other=group.deepCopy().put("id","other");
        other.putArray("key").add("luogo");
        other.putArray("when").addObject().put("field","tipo").putArray("in").add("Panca");
        plan.withArray("groups").add(other);
      }
      case "IDENTITY" -> leaf.put("role","IDENTITY");
      case "LOCAL_KEY" -> leaf.put("role","LOCAL_KEY").remove("propertyIri");
      case "RECORD_GROUP" -> plan.withArray("nodes").addObject().put("id","n").put("parent","record").putArray("path")
          .addObject().put("recordGroup","all").putArray("key");
      case "SCOPE" -> group.put("scope","SOURCE");
      default -> plan.get("leaves").forEach(l->((ObjectNode)l.get("target")).put("node","linked"));
    }
    String code=switch (defect) {
      case "MIXED" -> RowCsvNumbers.MIXED;
      case "NO_PROPERTY" -> "CSV_RECORD_PROPERTY_REQUIRED";
      default -> RowCsvNumbers.USAGE;
    };
    assertThatThrownBy(()->RowCsvNumbers.check(basis)).hasMessage(code);
    assertThat(RowRefusal.correctable(code)).isTrue();
    assertThat(RowRefusal.instruction(code)).doesNotContain("La verifica ha respinto");
  }

  /** Three columns: what the row says of itself, and the key and one value of the object linked to it. */
  private ObjectNode linked(String csv,String reader) {
    var basis=basis(csv);
    RowCsvAccessTest.restrict(basis);
    RowCsvAccessTest.link(basis);
    ((ObjectNode)basis.at("/plan/nodes/0/path/0")).putArray("key").add("via");
    var value=(ObjectNode)basis.at("/plan/leaves/2");
    value.put("reader",reader);
    ((ObjectNode)value.get("target")).put("node","detail");
    return basis;
  }

  /** Equal rows name the same object. It is shared, and it says the same thing for both. */
  @Test void rowsThatAgreeShareTheirLinkedObject() {
    String csv="luogo;via;cap\nParco;A;1\nParco;A;1\nPiazza;B;2\nViale;A;1\n";
    var basis=linked(csv,"IDENTITY");
    assertThat(RowCsvFiles.outcome(read(basis,csv))).containsExactly("all","all","all","all");
    // Rows with a key of their own keep the rule they had.
    ((ObjectNode)basis.at("/plan/groups/0")).putArray("key").add("luogo");
    assertThat(RowCsvFiles.freeze(basis,csv.getBytes(StandardCharsets.UTF_8)).issues()).containsExactly("NODE_KEY_REPEATED");
  }

  @Test void onlyTheRowsThatContradictEachOtherWait() {
    String csv="luogo;via;cap\nParco;A;1\nPiazza;B;2\nViale;A;3\nPorto;B;2\nMolo;C;\nRiva;C;9\nFaro;A;1\n";
    var basis=linked(csv,"IDENTITY");
    var frozen=read(basis,csv);
    assertThat(RowCsvFiles.outcome(frozen)).containsExactly("!KEY_REPEATED","all","!KEY_REPEATED","all",
        "!KEY_REPEATED","!KEY_REPEATED","!KEY_REPEATED");
    assertThat(frozen.issues()).isEmpty();
    var sheet=new RowCsvSheet(basis,csv.getBytes(StandardCharsets.UTF_8),RowCsvChoices.NONE).view();
    assertThat(sheet.at("/groups/0/text").asText()).isEqualTo("Stesso elemento collegato di altre righe, ma con valori diversi");
    assertThat(sheet.at("/groups/0/shown/2/reason").asText())
        .isEqualTo("Stesso elemento collegato della riga 7, ma con valori diversi");
    assertThat(sheet.at("/groups/0/shown/0/reason").asText())
        .isEqualTo("Stesso elemento collegato delle righe 4, 8, ma con valori diversi");
    // A row that is not data contradicts nobody.
    var choices=new RowCsvChoices(new TreeSet<>(List.of(2,4)),Set.of());
    assertThat(RowCsvFiles.outcome(RowCsv.freeze(basis,csv.getBytes(StandardCharsets.UTF_8),choices)))
        .containsExactly("all","all","!NOT_A_RECORD","all","!NOT_A_RECORD","all","all");
  }

  /** What counts is the value that UDP publishes, not how the source writes it. Plain text is published as it is. */
  @ParameterizedTest
  @CsvSource({"DECIMAL_COMMA_V1,'1,0','1',true","DECIMAL_COMMA_V1,'1,0','1,1',false","TEXT_NFC_TRIM_V1,'x ','x',true",
      "IDENTITY,'x ','x',false","IDENTITY,x,x,true","VALUE_MAP_V1,B,B,true","VALUE_MAP_V1,B,R,false"})
  void theSameValueCanBeWrittenInTwoWays(String reader,String one,String two,boolean same) {
    String csv="luogo;via;cap\nParco;A;"+one+"\nViale;A;"+two+"\n";
    assertThat(RowCsvFiles.outcome(RowCsvFiles.freeze(linked(csv,reader),csv.getBytes(StandardCharsets.UTF_8))))
        .containsOnly(same?"all":"!KEY_REPEATED");
  }

  private static final Path LINKED=Path.of("contracts/ouf.csv-linked-rows.v1/vectors.json");

  /** Shared with Ingestion: a row that gets another label there stops the whole list. */
  static Stream<Arguments> linkedRows() throws Exception {
    byte[] bytes=Files.readAllBytes(LINKED);
    assertThat(RowCsv.digest(bytes)).isEqualTo("sha256:4d9d2310db5371f2609a4bd758c6d48e8ebc59961ad4dd17a3dc51fee55b106c");
    var doc=parse(bytes);
    return StreamSupport.stream(doc.required("cases").spliterator(),false).map(c->Arguments.of(c.get("id").asText(),
        doc.get("plans").required(c.get("plan").asText()),doc.at("/conventions/header"),c));
  }

  @ParameterizedTest(name="{0}") @MethodSource("linkedRows")
  void linkedRowsOfTheSharedTable(String id,JsonNode plan,JsonNode header,JsonNode input) {
    var csv=new StringJoiner("\n","","\n");
    csv.add(StreamSupport.stream(header.spliterator(),false).map(JsonNode::asText).collect(Collectors.joining(";")));
    var broken=input.path("unreadable");
    int row=0;
    for (var cells:input.get("rows")) {
      int width=has(broken,row++)?cells.size():header.size();
      csv.add(IntStream.range(0,width).mapToObj(i->cells.path(i).asText("")).collect(Collectors.joining(";")));
    }
    var bytes=csv.toString().getBytes(StandardCharsets.UTF_8);
    var basis=RowCsvPopulationTest.basis(plan,bytes);
    RowV2.csvAccess(basis,false);
    var removed=new TreeSet<Integer>();
    input.path("notRecords").forEach(i->removed.add(i.intValue()));
    var frozen=RowCsv.freeze(basis,bytes,new RowCsvChoices(removed,Set.of()));
    assertThat(JSON.<JsonNode>valueToTree(RowCsvFiles.outcome(frozen))).isEqualTo(input.at("/expect/labels"));
    assertThat(JSON.<JsonNode>valueToTree(frozen.issues())).isEqualTo(input.at("/expect/issues"));
    // Rows that wait do not stop the list, as long as one enters.
    if (frozen.issues().isEmpty() && frozen.rows().outcome().toString().contains("\"all\"")) RowCsv.keys(basis,frozen,false);
  }

  private static boolean has(JsonNode indexes,int row) {
    for (var i:indexes) if (i.intValue()==row) return true;
    return false;
  }

  @Test void aLinkedCodeThatCannotBeReadIsNotOfferedAsAnOptionalLink() {
    String csv="luogo;via;cap\nParco;1;A\nPiazza;bad;B\n";
    var basis=linked(csv,"IDENTITY");
    ((ObjectNode)basis.at("/plan/leaves/1")).put("reader","INTEGER_V1");
    var frozen=read(basis,csv);
    assertThat(RowCsvFiles.outcome(frozen)).containsExactly("all","!NODE_KEY_MISSING");
    assertThat(frozen.rows().better()).isEmpty();
    assertThat(new RowCsvSheet(basis,csv.getBytes(StandardCharsets.UTF_8),RowCsvChoices.NONE).view().at("/groups/0/text").asText())
        .isEqualTo("Il codice di un elemento collegato manca o non si può leggere");
  }

  @Test void transformationsAndInputsAreComparedAsTheyArePublished() {
    String csv="luogo;via;cap;altro\nParco;A;Uno  due;1\nViale;A;UNO DUE;1\nMolo;B;x;1\nRiva;B;x;2\n";
    var basis=linked(csv,"IDENTITY");
    var leaf=(ObjectNode)basis.at("/plan/leaves/2");
    assertThat(RowCsvFiles.outcome(RowCsvFiles.freeze(basis,csv.getBytes(StandardCharsets.UTF_8))))
        .containsExactly("!KEY_REPEATED","!KEY_REPEATED","all","all");
    leaf.putArray("transformations").add("SPACES_V1").add("UPPER_ASCII_V1");
    assertThat(RowCsvFiles.outcome(RowCsvFiles.freeze(basis,csv.getBytes(StandardCharsets.UTF_8)))).containsOnly("all");
    leaf.remove("transformations");
    // The other column decides what the object says, although it belongs to the row.
    var inputs=leaf.putObject("constructor").put("constructorId","TEXT_JOIN_V1").putArray("inputs");
    for (var field:List.of("cap","altro")) inputs.addObject().put("fieldName",field).put("role","part").put("reader","TEXT_NFC_TRIM_V1");
    leaf.putArray("dependsOn").add("altro");
    assertThat(RowCsvFiles.outcome(RowCsvFiles.freeze(basis,csv.getBytes(StandardCharsets.UTF_8)))).containsOnly("!KEY_REPEATED");
  }

  @Test void aForgottenKeyAndAnotherSourceAreNotNumbered() {
    var basis=basis("luogo\nParco\n");
    assertThat(RowCsvNumbers.numbered(basis)).isTrue();
    // Two groups, both without a key.
    var plan=(ObjectNode)basis.get("plan");
    ObjectNode second=plan.at("/groups/0").deepCopy();
    plan.withArray("groups").add(second.put("id","second"));
    assertThat(RowCsvNumbers.check(basis)).isTrue();
    second.remove("key");
    assertThat(RowCsvNumbers.numbered(basis)).isFalse();
    second.put("action","EXCLUDE");
    assertThat(RowCsvNumbers.numbered(basis)).isTrue();
    // The published mapping has the same parts, with other names.
    var mapping=JSON.createObjectNode();
    mapping.set("source",JSON.createObjectNode().put("mode","CSV"));
    mapping.set("groups",plan.get("groups"));
    mapping.set("include",plan.get("leaves"));
    assertThat(RowCsvNumbers.check(mapping)).isTrue();
    ((ObjectNode)basis.get("source")).put("mode","SCHEMA");
    assertThat(RowCsvNumbers.check(basis)).isFalse();
  }

  /** The same cases hold in Ingestion and UDP: three different answers would stop the installation. */
  @ParameterizedTest
  @CsvSource({"true,true,none,OPEN","true,false,none,RESTRICTED","false,true,none,RESTRICTED",
      "true,true,open,OPEN","true,true,restricted,RESTRICTED"})
  void rowsWithoutACodeCanHaveOpenLinks(boolean row,boolean child,String linkKey,String expected) {
    var basis=basis("luogo;tipo;code\nParco;Panca;1\n");
    RowCsvAccessTest.restrict(basis);
    RowCsvAccessTest.link(basis);
    var leaves=(ArrayNode)basis.at("/plan/leaves");
    if (row) open(leaves.get(0));
    if (child) open(leaves.get(1));
    if (linkKey.equals("none")) leaves.remove(2);
    else {
      ((ObjectNode)leaves.get(2).get("target")).put("node","detail");
      if (linkKey.equals("open")) open(leaves.get(2));
      ((ObjectNode)basis.at("/plan/nodes/0/path/0")).putArray("key").add("code");
    }
    assertThat(RowCsvLinks.labels(basis,true)).containsOnly(entry("urn:link",expected));
    assertThat(RowCsvLinks.labels(basis,false)).containsOnly(entry("urn:link","RESTRICTED"));
    // With and without a code in the same file nothing is open.
    ObjectNode other=basis.at("/plan/groups/0").deepCopy();
    other.put("id","other").putArray("key").add("luogo");
    basis.withArray("/plan/groups").add(other);
    assertThat(RowCsvLinks.labels(basis,true)).containsOnly(entry("urn:link","RESTRICTED"));
  }

  private static void open(JsonNode leaf) { ((ObjectNode)leaf).put("dataAccessLabel","OPEN").put("accessReason",RowV2.OPEN_REASON); }
}
