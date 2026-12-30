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

class RowCsvRowsTest {
  @Test void onlyTheNullTupleOfExcludedRowsDisappears() {
    var random=new Random(775);
    for(int n=0;n<100;n++) {
      int out=1+random.nextInt(6);
      var csv=new StringBuilder("id,code,aux\n".repeat(1+out));
      var missing=new HashSet<String>();
      int count=0;
      for(int i=1;i<=30;i++) {
        String code=random.nextBoolean()?"":"ok";
        String aux=random.nextBoolean() && n%2==0?"":"a"+random.nextInt(8);
        csv.append(i+","+code+","+aux+"\n");
        if(code.isEmpty()) { missing.add(aux); count++; }
      }
      var basis=basis(csv.toString(),",","id");
      var file=RowCsv.freeze(basis,bytes(csv.toString()),RowCsvChoices.NONE);
      var proposal=JSON.createObjectNode();
      for(String field:List.of("code","aux")) proposal.withArray("fields").addObject().put("field",field);
      var tuple=RowCsvRows.nullTuple(proposal,file.columns(),basis.get("plan"),file.asset().get("rowGroups"));
      var summary=JSON.createObjectNode();
      int distinct=missing.size()+(missing.contains("")?0:1);
      summary.putObject("rows").put("total",30+out).put("matched",30-count).put("missing",count+out);
      summary.putObject("distinct").put("total",distinct+1).put("matched",1).put("missing",distinct);
      RowCsvRows.onlyEntering(summary,out,tuple);
      assertThat(summary.at("/distinct/missing").intValue()).isEqualTo(missing.size());
      for(var entry:summary.get("distinct").properties())
        assertThat(summary.get("rows").get(entry.getKey()).intValue()).isGreaterThanOrEqualTo(entry.getValue().intValue());
    }
  }

  @Test void onlyEnteringUsesTheOriginalInputsAndDateCategory() {
    String csv="id,code,aux,day\nid,code,aux,day\n1,,X,2024-01-01\n2,ok,Y,2024-01-02\n";
    var basis=basis(csv,",","id");
    var file=RowCsv.freeze(basis,bytes(csv),RowCsvChoices.NONE);
    var plan=basis.get("plan");
    var outcome=file.asset().get("rowGroups");
    var proposal=JSON.createObjectNode();
    proposal.putArray("fields").addObject().put("field","code");
    proposal.withArray("fields").addObject().put("field","aux");
    for(String category:List.of("missing","unmatched","negative")) {
      if (!"missing".equals(category)) proposal.putObject("validity").put("field","day");
      if ("negative".equals(category)) proposal.put("contract",CodelistCsvV2.PROPOSAL3);
      var tuple=RowCsvRows.nullTuple(proposal,file.columns(),plan,outcome);
      assertThat(tuple.path("category").asText()).isEqualTo(category);
      var summary=JSON.createObjectNode();
      for(String key:List.of("rows","distinct"))
        summary.putObject(key).put("total",3).put("missing",1).put(category,"missing".equals(category)?2:1);
      RowCsvRows.onlyEntering(summary,1,tuple);
      for(String key:List.of("rows","distinct")) assertThat(summary.get(key).get("missing").asInt()).isOne();
    }
  }

  @Test void permanentColumnFailuresAreLocal() {
    for(String reason:List.of("ORIGINAL_LIMIT","DISTINCT_LIMIT","EVIDENCE_LIMIT","DATE_NOT_RECOGNIZED","CODELIST_COVERAGE"))
      assertThat(CodelistCsvV2.unrecognized(CodelistCsvV2.pending(JSON.createObjectNode().put("field","a"),reason).summary)).as(reason).isTrue();
  }

  @Test void attestedTitlesAreStructural() {
    for(String title:List.of("Basic rate","Bearer bond","Password reset count","token")) {
      var event=JSON.createObjectNode();
      event.putArray("measures").addObject().put("field",title);
      var mapping=JSON.createObjectNode();
      mapping.putArray("include").addObject().put("field",title);
      SourceApiService.checkOutcomeMetadata(event,mapping);
      assertThatThrownBy(()->SourceApiService.checkOutcomeMetadata(event.put("note","Basic rate"),mapping))
          .hasMessage("ONB_API_PLAINTEXT_FORBIDDEN");
      event.remove("note");
      mapping.putArray("include");
      assertThatThrownBy(()->SourceApiService.checkOutcomeMetadata(event,mapping)).hasMessage("REPORT_FIELD");
    }
  }

  @Test void frequenciesMatchDeliveredCells() {
    var huge="x".repeat(RowCsv.MAX_CELL_CHARS);
    var csv="id,a\n1,"+huge+"a\n1,"+huge+"b\n2,42\n3,42\n4,\n";
    var basis=basis(csv,",","id");
    var source=basis.get("source");
    var frozen=RowCsv.freeze(basis,bytes(csv),RowCsvChoices.NONE);
    var page=RowCsv.page(basis,frozen.columns(),hash(source),0,5);
    var freq=JSON.createObjectNode();
    for (var cell:page.at("/columns/a")) if (!cell.isNull())
      freq.put(cell.textValue(),freq.path(cell.textValue()).asInt()+1);
    assertThat(freq).isEqualTo(JSON.createObjectNode().put("42",2));
    var stats=source.at("/observed/columns/a");
    assertThat(stats.path("frequenciesHash").asText()).isEqualTo(hash(freq));
    assertThat(stats.path("nullCount").asInt()).isEqualTo(3);
    assertThat(stats.path("distinctCount").asInt()).isOne();
    var proofs=RowCsv.prove("fixture",source.get("unitProfileRef"),"projection-1",",",bytes(csv),RowCsvReaderProofs.V1);
    assertThat(proofs.source()).isEqualTo(source);
    assertThat(proofs.full().at("/columns/1/nullCount").asInt()).isEqualTo(3);
    assertThat(proofs.full().at("/columns/1/INTEGER_V1/validCount").asInt()).isEqualTo(2);
    var values=new RowCsvValues(source,bytes(csv)).page(0).at("/columns/1");
    assertThat(values.path("empty").asInt()).isEqualTo(3);
    assertThat(values.path("values")).isEqualTo(JSON.valueToTree(List.of(List.of("42",2))));
    var tally=new RowCsvTally(proofs.contract(),bytes(csv).length);
    var profile=new CsvFormatAdapter().countedProfile(bytes(csv),tally);
    assertThat(profile.columns().get(1).dataType()).isEqualTo("LONG");
    assertThat(profile.columns().get(1).distinctValues()).isOne();
    assertThat(tally.finish(RowCsv.digest(bytes(csv))).stats().get(1).frequencies()).isEqualTo(hash(freq));
    assertThat(RowCsvFiles.outcome(frozen)).containsExactly("!KEY_REPEATED","!KEY_REPEATED","all","all","all");
  }

  @Test void differentOversizedValuesNeverProveIdenticalRows() {
    var huge="x".repeat(RowCsv.MAX_CELL_CHARS);
    var csv="id,a\n1,"+huge+"a\n1,"+huge+"b\n2,ok\n";
    var basis=basis(csv,",","id");
    var guaranteed=new RowCsvChoices(new TreeSet<>(),Set.of(List.of("id")));
    for (var action:List.of("INCLUDE","EXCLUDE")) {
      basis.withObject("/plan/leaves/1").put("action",action);
      var frozen=RowCsv.freeze(basis,bytes(csv),guaranteed);
      assertThat(frozen.rows().twins()).isEmpty();
      assertThat(RowCsvFiles.outcome(frozen)).containsExactly("!KEY_REPEATED","!KEY_REPEATED","all");
    }
  }

  @Test void oversizedKeysAreMissingAndDoNotCollide() {
    var limit="x".repeat(RowCsv.MAX_CELL_CHARS);
    var csv="id,a\n"+limit+"a,1\n"+limit+"b,2\n3,"+limit+"\n";
    var basis=basis(csv,",","id");
    var frozen=RowCsv.freeze(basis,bytes(csv),RowCsvChoices.NONE);
    assertThat(RowCsvFiles.outcome(frozen)).containsExactly("!KEY_MISSING","!KEY_MISSING","all");
    assertThat(frozen.columns().at("/a/2").textValue()).isEqualTo(limit);
    assertThat(basis.at("/source/observed/columns/id/nullCount").asInt()).isEqualTo(2);
    assertThat(basis.at("/source/observed/columns/id/frequenciesHash").asText())
        .isEqualTo(hash(JSON.createObjectNode().put("3",1)));
  }

  @Test void oversizedRowsStayLocal() {
    String value="x".repeat(750000);
    String csv="id,a,b,c\n1,"+String.join(",",Collections.nCopies(3,value))+"\n2,a,b,c\n";
    var basis=basis(csv,",","id");
    var result=rows(basis,csv);
    var sheet=new RowCsvSheet(basis,bytes(csv),RowCsvChoices.NONE);
    assertThat(sheet.at(2,basis.get("source"),bytes(csv)).path("reason").asText()).contains("dimensione");
    var frozen=RowCsv.freeze(basis,bytes(csv),RowCsvChoices.NONE);
    assertThat(RowCsv.page(basis,frozen.columns(),hash(basis.get("source")),0,2).at("/columns/a/1").asText()).isEqualTo("a");
    assertThat(basis.at("/source/observed/columns/a/nullCount").asInt()).isOne();
    assertThat(basis.at("/source/observed/columns/a/frequenciesHash").asText())
        .isEqualTo(hash(JSON.createObjectNode().put("a",1)));
    assertThat(result.getFirst()).startsWith("!");
    assertThat(result.getLast()).doesNotStartWith("!");
  }

  @Test void oversizedCellsStayLocal() {
    String huge="x".repeat(1000001);
    String csv="id,a\n1,"+huge+"\n"+huge+",x\n3,z\n";
    var frozen=RowCsv.freeze(basis(csv,",","id"),bytes(csv),RowCsvChoices.NONE);
    assertThat(frozen.columns().at("/a/0").isNull()).isTrue();
    var marker=JSON.createObjectNode().put("cellType","OVERSIZED_TEXT");
    var first=JSON.createObjectNode().put("id","1");
    first.set("a",marker);
    var second=JSON.createObjectNode().put("a","x");
    second.set("id",marker);
    assertThat(frozen.asset().get("rowHashes")).isEqualTo(JSON.createArrayNode().add(hash(first))
        .add(hash(second)).add(hash(JSON.createObjectNode().put("id","3").put("a","z"))));
    assertThat(RowCsvFiles.outcome(frozen)).containsExactly("all","!KEY_MISSING","all");
    var excluded=basis(csv,",","id");
    excluded.withObject("/plan/leaves/1").put("action","EXCLUDE");
    assertThat(rows(excluded,csv)).containsExactly("all","!KEY_MISSING","all");
  }

  @Test void markerIsDistinctFromAnEmptyCellAndLiteralJson() {
    var literal="{\"cellType\":\"OVERSIZED_TEXT\"}";
    String csv="id,a\n1,\n1,\""+literal.replace("\"","\"\"")+"\"\n1,"+"x".repeat(1_000_001)+"\n";
    var frozen=RowCsv.freeze(basis(csv,",","id"),bytes(csv),RowCsvChoices.NONE);
    var row=JSON.createObjectNode().put("id","1");
    var expected=JSON.createArrayNode().add(hash(row.putNull("a"))).add(hash(row.put("a",literal)));
    row.putObject("a").put("cellType","OVERSIZED_TEXT");
    assertThat(frozen.asset().path("rowHashes")).isEqualTo(expected.add(hash(row)));
  }

  @Test void sameApprovalAsIngestionOversizedKeyKeepsBothNeighbours() throws Exception {
    var huge="x".repeat(1_000_001);
    var csv="id_sede;titolo;nome1;nome2;nome3\nS0;"+huge+";Luogo 0;Luogo 0;Luogo 0\n"
        +huge+";Modulo 1;Luogo 1;Luogo 1;Luogo 1\nS2;Modulo 2;Luogo 2;Luogo 2;Luogo 2\n";
    var frozen=RowCsv.freeze(basis(csv,";","id_sede"),bytes(csv),RowCsvChoices.NONE);
    assertThat(RowCsvFiles.outcome(frozen)).containsExactly("all","!KEY_MISSING","all");
    var sha=java.security.MessageDigest.getInstance("SHA-256");
    assertThat(frozen.asset().path("fileHash").asText()).isEqualTo("sha256:"+HexFormat.of().formatHex(sha.digest(bytes(csv))));
    for(int i=0;i<3;i++) {
      var row=JSON.createObjectNode().put("id_sede","S"+i).put("titolo","Modulo "+i);
      for(int n=1;n<=3;n++) row.put("nome"+n,"Luogo "+i);
      if(i<2) row.putObject(i==0?"titolo":"id_sede").put("cellType","OVERSIZED_TEXT");
      assertThat(frozen.asset().at("/rowHashes/"+i).asText()).isEqualTo(hash(row));
    }
  }
  // Shared with Ingestion, which reads the same bytes: a change here is a change there.
  static final String CASES="d159eabe61234eb1ef3e7d17229549ac2a5333cee127d3bba4cf44b5433a6dda";

  private final JsonNode vector;

  RowCsvRowsTest() throws Exception {
    vector=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
  }

  /** One group for every row. The key columns are text unless a test changes their reader. */
  private ObjectNode basis(String csv,String sep,String... key) {
    ObjectNode basis=vector.at("/rounds/0/proposal/basis").deepCopy();
    basis.set("source",RowCsv.source("fixture",vector.at("/pin/unitProfileRef"),"projection-1",sep,bytes(csv)));
    var leaves=((ObjectNode)basis.get("plan")).putArray("leaves");
    for (var name:basis.at("/source/projection/header")) {
      ObjectNode leaf=vector.at("/rounds/0/proposal/basis/plan/leaves/0").deepCopy();
      leaf.set("field",name);
      leaves.add(leaf);
    }
    var group=group(basis);
    group.remove("key");
    if (key.length>0) for (var name:key) group.withArray("key").add(name);
    return basis;
  }

  private static ObjectNode group(JsonNode basis) { return (ObjectNode)basis.at("/plan/groups/0"); }
  private static byte[] bytes(String csv) { return csv.getBytes(StandardCharsets.UTF_8); }

  private static ObjectNode step(ObjectNode basis,String... key) {
    var node=((ObjectNode)basis.get("plan")).withArray("nodes").addObject().put("id","linked").put("parent","record");
    var step=node.putArray("path").addObject();
    for (var name:key) step.withArray("key").add(name);
    return step;
  }

  private static List<String> rows(ObjectNode basis,String csv,RowCsvChoices choices) {
    return RowCsvFiles.outcome(RowCsv.freeze(basis,bytes(csv),choices));
  }
  private static List<String> rows(ObjectNode basis,String csv) { return rows(basis,csv,RowCsvChoices.NONE); }

  private static RowCsvChoices without(Integer... rows) { return new RowCsvChoices(new TreeSet<>(List.of(rows)),Set.of()); }
  private static RowCsvChoices guaranteed(String... key) { return new RowCsvChoices(new TreeSet<>(),Set.of(List.of(key))); }

  @Test void sameBytesSameRowsAsIngestion() throws Exception {
    var raw=Files.readAllBytes(Path.of("src/test/resources/csv-row-cases/cases.json"));
    assertThat(RowCsv.digest(raw)).isEqualTo("sha256:"+CASES);
    int n=0;
    for (var item:JSON.readTree(raw).get("cases")) {
      String csv=item.get("csv").asText(),sep=item.get("delimiter").asText();
      var basis=basis(csv,sep);
      var frozen=RowCsvFiles.freeze(basis,bytes(csv));
      var expected=item.get("rows");
      assertThat(basis.at("/source/observed/rowCount").asInt()).as(csv).isEqualTo(expected.size());
      for (int i=0;i<expected.size();i++) {
        var cells=JSON.createArrayNode();
        for (var column:frozen.columns()) cells.add(column.get(i));
        assertThat(cells).as(csv+" "+i).isEqualTo(expected.get(i).get("cells"));
        assertThat(frozen.asset().at("/rowGroups/"+i).asText()).as(csv+" "+i).isEqualTo(expected.get(i).path("code").asText("all"));
      }
      // The profile that opens the practice counts the same rows, with the same separator when the header can tell it.
      var tally=new RowCsvTally(RowCsvReaderProofs.contract(RowCsvReaderProofs.V3),raw.length);
      var profile=new CsvFormatAdapter().countedProfile(bytes(csv),tally);
      assertThat(profile.metadata()).containsEntry("rows",expected.size());
      var counted=RowCsv.count(sep,bytes(csv),RowCsvReaderProofs.contract(RowCsvReaderProofs.V3));
      assertThat(counted.rows()).isEqualTo(expected.size());
      assertThat(RowCsv.describe("fixture",vector.at("/pin/unitProfileRef"),"projection-1",sep,counted.fileHash(),counted.header(),
          counted.rows(),counted.stats())).isEqualTo(basis.get("source"));
      if (sep.equals(profile.metadata().get("delimiter"))) {
        n++;
        assertThat(tally.result(counted.fileHash()).orElseThrow().stats()).isEqualTo(counted.stats());
      }
    }
    assertThat(n).isGreaterThan(1);
  }

  /** 293 good rows and eight that are not: the shape of a real register with a few defects. */
  static String register(boolean defects) {
    var csv=new StringBuilder("codice;nome;quartiere\n");
    for (int i=1;i<=293;i++) {
      csv.append("P").append(i).append(";Nome ").append(i%100).append(";Q").append(i%7).append('\n');
      if (defects) csv.append(switch (i) {
        case 10 -> "P900;Corta\n";
        case 20 -> "P901;Lunga;Q1;resto\n";
        case 30 -> "codice;nome;quartiere\n";
        case 40 -> ";Senza codice;Q2\n";
        case 50 -> " ;Senza codice;Q2\n";
        case 60 -> "P902;Prima;Q1\n";
        case 70 -> "P902 ;Seconda;Q3\n";
        case 80 -> ";;Q2\n";
        default -> "";
      });
    }
    return csv.toString();
  }

  @Test void everyDefectHasItsReasonAndTheOtherRowsEnter() {
    var csv=register(true);
    var basis=basis(csv,";","codice");
    var plan=basis.get("plan").deepCopy();
    var frozen=RowCsvFiles.freeze(basis,bytes(csv));
    var out=RowCsvFiles.outcome(frozen);
    assertThat(out).hasSize(301);
    var held=new TreeMap<Integer,String>();
    for (int i=0;i<out.size();i++) if (!out.get(i).equals("all")) held.put(i,out.get(i));
    assertThat(held).isEqualTo(new TreeMap<>(Map.of(10,"!COLUMN_COUNT",21,"!COLUMN_COUNT",32,"!HEADER_REPEATED",
        43,"!KEY_MISSING",54,"!KEY_MISSING",65,"!KEY_REPEATED",76,"!KEY_REPEATED",87,"!KEY_MISSING")));
    assertThat(basis.get("plan")).isEqualTo(plan);
    assertThat(frozen.rows().related().get(65)).containsExactly(65,76);
    assertThat(RowCsvRows.counts(plan,frozen.asset().get("rowGroups")).json()).isEqualTo(parse("""
        {"rows":301,"entered":293,"held":8,"excluded":0,"codes":
          {"!COLUMN_COUNT":2,"!HEADER_REPEATED":1,"!KEY_MISSING":3,"!KEY_REPEATED":2}}
        """.getBytes(StandardCharsets.UTF_8)));
    RowCsv.keys(basis,frozen,false);
    // The rows that wait leave no trace in what is counted for the vocabularies.
    var entering=RowCsvRows.entering(plan,frozen.columns(),frozen.asset().get("rowGroups"));
    assertThat(entering.get("quartiere")).hasSize(301);
    assertThat(entering.at("/nome/65").isNull()).isTrue();
    assertThat(StreamSupport.stream(entering.get("nome").spliterator(),false).filter(JsonNode::isTextual).count()).isEqualTo(293);
    assertThat(RowCsvFiles.outcome(RowCsvFiles.freeze(basis(register(false),";","codice"),bytes(register(false))))).containsOnly("all");
  }

  @Test void aRuleOfThePlanIsNotAQuarantine() {
    String csv="codice;stato\n1;a\n2;b\n;b\n3;c\n4\n";
    var basis=basis(csv,";","codice");
    var plan=(ObjectNode)basis.get("plan");
    group(basis).putArray("when").addObject().put("field","stato").putArray("in").add("a");
    var out=plan.withArray("groups").addObject().put("id","chiusi").put("action","EXCLUDE").put("reason","Chiusi");
    out.putArray("when").addObject().put("field","stato").putArray("in").add("b");
    assertThat(rows(basis,csv)).containsExactly("all","chiusi","chiusi","!NO_GROUP","!COLUMN_COUNT");
    for (String field:List.of("id","reason")) {
      var forged=basis.deepCopy();
      ((ObjectNode)forged.at("/plan/groups/1")).put(field,"!NOT_A_RECORD");
      assertThatThrownBy(()->rows(forged,csv)).hasMessage("GROUP_REASON");
    }
  }

  @Test void uselessColumnsOfAKeyAreJudgedOnlyWhenNoRowWaits() {
    for (var file:Map.of("sede;piano\nA;1\nA;2\nA;2\nB;1\n",List.of("all","!KEY_REPEATED","!KEY_REPEATED","all"),
        "sede;piano\nA;1\nB;1\nA;\n",List.of("all","all","!KEY_MISSING")).entrySet()) {
      var basis=basis(file.getKey(),";","sede","piano");
      var frozen=RowCsvFiles.freeze(basis,bytes(file.getKey()));
      assertThat(RowCsvFiles.outcome(frozen)).isEqualTo(file.getValue());
      RowCsv.keys(basis,frozen,false);
    }
    String good="sede;piano\nA;1\nB;1\n";
    var basis=basis(good,";","sede","piano");
    assertThatThrownBy(()->RowCsv.keys(basis,RowCsvFiles.freeze(basis,bytes(good)),false)).hasMessage("KEY_UNIQUENESS_OR_MINIMALITY");
  }

  @ParameterizedTest @CsvSource({"INTEGER_V1,!KEY_REPEATED","IDENTITY,all","TEXT_NFC_TRIM_V1,all"})
  void twoKeysAreComparedAfterTheirReading(String reader,String expected) {
    String csv="codice;altro;riga\n7;x;1\n07;y;2\n8;z;3\n";
    var basis=basis(csv,";","codice");
    ((ObjectNode)basis.at("/plan/leaves/0")).put("reader",reader);
    assertThat(rows(basis,csv)).containsExactly(expected,expected,"all");
    // Never a copy: the spelling is not the same.
    assertThat(rows(basis,csv,guaranteed("codice"))).containsExactly(expected,expected,"all");
  }

  /** UDP compares normalized text: two rows that it would call the same object cannot both enter. */
  @ParameterizedTest @ValueSource(strings={"IDENTITY","TEXT_NFC_TRIM_V1"})
  void theSameTextWrittenWithOtherCharactersIsTheSameKey(String reader) {
    String csv="codice;altro\nCaff\u00e8;x\nCaffe\u0300;y\nT\u00e8;z\n";
    var basis=basis(csv,";","codice");
    ((ObjectNode)basis.at("/plan/leaves/0")).put("reader",reader);
    assertThat(rows(basis,csv)).containsExactly("!KEY_REPEATED","!KEY_REPEATED","all");
  }

  private ObjectNode references(String csv) {
    var basis=basis(csv,";","id");
    step(basis,"ref").put("recordGroup","all").set("classIri",group(basis).get("classIri"));
    basis.withObject("/plan/leaves/1/target").put("node","linked").put("role","PROPERTY");
    return basis;
  }

  @Test void missingReferencesCountOccurrencesAndLeaveTheRowsIntact() {
    String csv="id;ref\nA;B\nB;private\nC;private\n";
    var basis=references(csv);
    var file=RowCsv.freeze(basis,bytes(csv),RowCsvChoices.NONE);
    RowCsv.keys(basis,file,false);
    assertThat(RowCsvFiles.outcome(file)).containsExactly("all","all","all");
    var view=new RowCsvSheet(basis,bytes(csv),RowCsvChoices.NONE).view();
    assertThat(view.path("held").asInt()).isZero();
    assertThat(view.at("/relations/held").asInt()).isEqualTo(2);
    assertThat(view.at("/relations/total").asInt()).isEqualTo(3);
    assertThat(view.at("/relations/groups/0/code").asText()).isEqualTo("NO_MATCH");
    assertThat(view.at("/relations/groups/0/count").asInt()).isEqualTo(2);
    var told=RowCsvRowOutcome.of(basis.get("plan"),file.rows());
    var counts=new RowCsvReading(file,bytes(csv).length,true).frozen().counts(basis.get("plan"),false);
    assertThat(counts.get("relations")).isEqualTo(view.get("relations"));
    var decision=RowCsvRowOutcome.reviewed(basis,told,counts);
    assertThat(decision.has("heldRelations")).isFalse();
    var chat=CodelistChatProjection.workflow(Map.of("rowOutcome",decision));
    assertThat(chat.at("/rowOutcome/heldRelations").asInt()).isEqualTo(2);
    assertThat(chat.toString()).doesNotContain("private","NO_MATCH","relations","ordinals");
  }

  @Test void onlyAdmittedSourcesCountAndAConfirmedCopyIsOneDestination() {
    String csv="id;ref\nA;B\nB;Z\nB;Z\n";
    var basis=references(csv);
    var file=RowCsv.freeze(basis,bytes(csv),RowCsvChoices.NONE);
    RowCsv.keys(basis,file,false);
    assertThat(RowCsvFiles.outcome(file)).containsExactly("all","!KEY_REPEATED","!KEY_REPEATED");
    var all=new RowCsvSheet(basis,bytes(csv),RowCsvChoices.NONE).view().path("relations");
    assertThat(all.path("held").asInt()).isOne();
    assertThat(all.path("total").asInt()).isOne();
    assertThat(all.at("/groups/0/code").asText()).isEqualTo("MULTIPLE_MATCHES");
    var confirmed=new RowCsvSheet(basis,bytes(csv),guaranteed("id")).view().path("relations");
    assertThat(confirmed.path("held").asInt()).isOne();
    assertThat(confirmed.path("total").asInt()).isEqualTo(2);
    assertThat(confirmed.at("/groups/0/code").asText()).isEqualTo("NO_MATCH");
  }

  @Test void aDefinitiveCollisionAndAnAbsentTargetCanLeaveEveryLinkPrivate() {
    String csv="id;ref\nA;B\nC;X\nB;A\nB;C\n";
    var basis=references(csv);
    var file=RowCsv.freeze(basis,bytes(csv),guaranteed("id"));
    RowCsv.keys(basis,file,false);
    assertThat(RowCsvFiles.outcome(file)).containsExactly("all","all","!KEY_REPEATED","!KEY_REPEATED");
    var counts=file.counts(basis.get("plan"),false);
    assertThat(counts.get("entered").intValue()).isEqualTo(2);
    assertThat(counts.get("held").intValue()).isEqualTo(2);
    var links=counts.required("relations");
    assertThat(links.required("total").intValue()).isEqualTo(2);
    assertThat(links.get("held")).isEqualTo(links.get("total"));
    assertThat(links.at("/groups/0/code").asText()).isEqualTo("NO_MATCH");
    assertThat(links.at("/groups/1/code").asText()).isEqualTo("MULTIPLE_MATCHES");
    assertThat(file.rows().identical()).isEmpty();
  }

  @Test void onlyVersionedListsShareLotDestinationsAcrossGroups() {
    String csv="id;ref\nA;B\nB;A\n";
    var basis=references(csv);
    var other=group(basis).deepCopy().put("id","other");
    other.withArray("when").addObject().put("field","id").putArray("in").add("B");
    basis.withArray("/plan/groups").add(other);
    var file=RowCsv.freeze(basis,bytes(csv),RowCsvChoices.NONE);
    RowCsv.keys(basis,file,false);
    assertThat(file.counts(basis.get("plan"),false).at("/relations/held").asInt(-1)).isOne();
    assertThat(file.counts(basis.get("plan"),true).at("/relations/held").asInt(-1)).isZero();
  }

  @Test void aLinkedObjectWithoutItsKeyHoldsItsRow() {
    String csv="codice;via;civico\n1;a;1\n2;;\n3;b;\n4;c;2\n";
    var basis=basis(csv,";","codice");
    var step=step(basis,"via","civico");
    assertThat(rows(basis,csv)).containsExactly("all","!NODE_KEY_MISSING","!NODE_KEY_MISSING","all");
    step.put("optionalKey",true);
    assertThat(rows(basis,csv)).containsExactly("all","all","!NODE_KEY_MISSING","all");
    step.put("recordGroup","all");
    assertThat(rows(basis,csv)).containsExactly("all","!NODE_KEY_MISSING","!NODE_KEY_MISSING","all");
  }

  private static final String THREE="codice;nome;nota\n1;a;x\n1;a;x\n1;a;x\n2;b;x\n";

  @Test void identicalRowsEnterOnceOnlyIfTheSourceGuaranteesTheKey() {
    for (int copies:List.of(2,3)) {
      String csv=copies==3?THREE:THREE.replaceFirst("1;a;x\n","");
      var basis=basis(csv,";","codice");
      var wait=new ArrayList<>(Collections.nCopies(copies,"!KEY_REPEATED"));
      wait.add("all");
      assertThat(rows(basis,csv)).isEqualTo(wait);
      assertThat(rows(basis,csv,guaranteed("nome"))).isEqualTo(wait);
      var once=new ArrayList<>(Collections.nCopies(copies,"!IDENTICAL_COPY"));
      once.set(0,"all");
      once.add("all");
      var frozen=RowCsv.freeze(basis,bytes(csv),guaranteed("codice"));
      assertThat(RowCsvFiles.outcome(frozen)).isEqualTo(once);
      assertThat(frozen.rows().related()).containsEntry(1,List.of(0)).doesNotContainKey(0);
      assertThat(frozen.rows().twins()).containsExactly(new RowCsvRows.Twins(List.of("codice"),IntStream.range(0,copies).boxed().toList()));
    }
  }

  @ParameterizedTest @ValueSource(strings={
      "codice;nome;nota\n1;a;x\n1;a;x\n1;b;x\n","codice;nome;nota\n1;a;x\n1;a ;x\n1;a;x\n","codice;nome;nota\n1;a;x\n1;a;X\n1 ;a;x\n"})
  void rowsThatDifferInAnyCellAllWait(String csv) {
    var basis=basis(csv,";","codice");
    // The column that differs is not even published.
    for (int column=1;column<3;column++) ((ObjectNode)basis.at("/plan/leaves/"+column)).put("action","EXCLUDE");
    var frozen=RowCsv.freeze(basis,bytes(csv),guaranteed("codice"));
    assertThat(RowCsvFiles.outcome(frozen)).containsOnly("!KEY_REPEATED");
    assertThat(frozen.rows().twins()).isEmpty();
  }

  @Test void theAnswerBelongsToTheKeyColumn() {
    String csv="codice;alternativa\nA;X\nA;X\n";
    var plan=basis(csv,";","codice");
    var yes=guaranteed("codice");
    group(plan).put("reason","Altra regola");
    assertThat(yes.of(plan)).isEqualTo(yes);
    group(plan).putArray("key").add("alternativa");
    assertThat(yes.of(plan)).isEqualTo(RowCsvChoices.NONE);
    assertThat(rows(plan,csv,yes.of(plan))).containsOnly("!KEY_REPEATED");
  }

  @Test void pagesKeepTheOriginalCellsButMarkOnlyDecisionsInTheirRange() {
    String csv="X;Y\n1;a\n2;b\n3;c\n4;d\n";
    var plan=basis(csv,";","X");
    var read=RowCsvReading.of(plan,bytes(csv),without(1,3),null,null);
    assertThat(read.digest()).isEqualTo(hash(RowCsvFiles.columns(plan,bytes(csv))));
    String digest=hash(plan.get("source"));
    var page=RowCsv.page(plan,read,digest,1,2,4096);
    assertThat(page.at("/columns/X")).isEqualTo(JSON.valueToTree(List.of("2","3")));
    assertThat(page.path("notRecords")).isEqualTo(JSON.valueToTree(List.of(1)));
    assertThat(RowCsv.page(plan,read,digest,3,2,4096).path("notRecords")).isEqualTo(JSON.valueToTree(List.of(3)));
    assertThat(RowCsv.page(plan,read,digest,0,1,4096).path("notRecords")).isEqualTo(JSON.createArrayNode());
    int size=bytes(canonical(page)).length;
    var smaller=RowCsv.page(plan,read,digest,1,3,size);
    assertThat(smaller.path("nextOffset").intValue()).isEqualTo(2);
    assertThat(smaller.path("notRecords")).isEqualTo(JSON.valueToTree(List.of(1)));
  }

  @Test void confirmationCannotLeaveARedundantKey() {
    String csv="X;Y\n1;a\n1;a\n2;a\n";
    var plan=basis(csv,";","X","Y");
    var answer=RowCsv.freeze(plan,bytes(csv),guaranteed("X","Y"));
    assertThatThrownBy(()->RowCsv.keys(plan,answer,false)).hasMessage(RowCsvRows.REDUNDANT);
    assertThat(told(plan,csv,RowCsvChoices.NONE).path("questions")).isEmpty();
    assertThat(new RowCsvSheet(plan,bytes(csv),RowCsvChoices.NONE).view().get("questions")).isEmpty();
  }

  @Test void aMissingLinkedKeyCannotBeFixedByConfirmingCopies() {
    String csv="codice;via\n1;\n1;\n";
    var plan=basis(csv,";","codice");
    step(plan,"via");
    for (var choice:List.of(RowCsvChoices.NONE,guaranteed("codice"))) {
      var result=told(plan,csv,choice);
      assertThat(result.get("entered").asInt()).isZero();
      assertThat(result.get("held").asInt()).isEqualTo(2);
      assertThat(result.get("questions")).isEmpty();
      assertThat(new RowCsvSheet(plan,bytes(csv),choice).view().get("questions")).isEmpty();
    }
  }

  @Test void rowsWithoutLinksStillCollideOnTheAlternativeKey() {
    String csv="codice;alternativa;via\nA;X;u\nA;Y;v\nB;X;\nC;Y;\n";
    var plan=basis(csv,";","codice");
    step(plan,"via");
    var questions=RowCsvFiles.freeze(plan,bytes(csv)).rows().better();
    group(plan).putArray("key").add("alternativa");
    var actual=told(plan,csv,RowCsvChoices.NONE).get("entered").asInt();
    assertThat(actual).isZero();
    assertThat(questions).noneMatch(q->"alternativa".equals(q.question().alternative()));
    for (var q:questions) if (q.code().equals(RowCsvRows.REDUNDANT)) {
      group(plan).putArray("key").add(q.question().alternative());
      assertThat(q.question().no().entered()).isEqualTo(told(plan,csv,RowCsvChoices.NONE).get("entered").asInt());
    }
  }

  @Test void alternativeAndSentenceCountBothGroups() {
    String csv="codice;alternativa;tipo\nA;X;a\nB;Y;a\nC;Z;a\nD;X;b\nD;Y;b\n";
    var plan=basis(csv,";","codice");
    var other=group(plan).deepCopy().put("id","second");
    other.putArray("when").addObject().put("field","tipo").putArray("in").add("b");
    ((ArrayNode)plan.at("/plan/groups")).add(other);
    var suggestion=RowCsvFiles.freeze(plan,bytes(csv)).rows().better().getFirst();
    var question=suggestion.question();
    assertThat(question.yes().entered()).isEqualTo(3);
    assertThat(question.no().entered()).isEqualTo(5);
    assertThat(suggestion.message()).contains("«second»","entrano "+question.yes().entered()+" righe su 5",
        "«alternativa» ne entrerebbero "+question.no().entered());
    other.putArray("key").add(question.alternative());
    assertThat(told(plan,csv,RowCsvChoices.NONE).get("entered").asInt()).isEqualTo(question.no().entered());
  }

  @Test void alternativesCountSurvivorsAndCollisionsAcrossThreeGroups() {
    String csv="G;X;Y\nA;1;2\nA;2;b\nA;3;c\nA;4;d\nB;1;e\nB;2;f\nB;3;g\nB;4;h\nC;3;i\nC;9;j\n";
    var plan=basis(csv,";","X");
    for (String id:List.of("B","C")) {
      var extra=group(plan).deepCopy().put("id",id);
      extra.putArray("when").addObject().put("field","G").putArray("in").add(id);
      ((ArrayNode)plan.at("/plan/groups")).add(extra);
    }
    var suggestions=RowCsvFiles.freeze(plan,bytes(csv)).rows().better();
    assertThat(suggestions).hasSize(3);
    for (int i=0;i<3;i++) {
      var changed=plan.deepCopy();
      var q=suggestions.get(i).question();
      assertThat(q.alternative()).isEqualTo("Y");
      ((ObjectNode)changed.at("/plan/groups/"+i)).putArray("key").add("Y");
      assertThat(q.no().entered()).isEqualTo(told(changed,csv,RowCsvChoices.NONE).path("entered").intValue());
    }
  }

  @Test void anAlternativeCannotSplitAnOwnerAndPromiseBothRowsAfterAChoice() {
    String csv="X;Y;Z\n1;a;link\n1;b;link\n2;c;other\n3;d;out\n";
    var plan=basis(csv,";","X");
    step(plan,"Z");
    var choices=without(3);
    var suggestions=RowCsv.freeze(plan,bytes(csv),choices).rows().better();
    group(plan).putArray("key").add("Y");
    assertThat(told(plan,csv,choices).path("entered").intValue()).isOne();
    assertThat(suggestions).isEmpty();
  }

  @Test void restoringARowCannotReuseALinkOfAnotherOwner() {
    String csv="X;Y;Z\n;a;link\n2;b;link\n3;c;out\n";
    var plan=basis(csv,";","X");
    step(plan,"Z");
    var choices=without(2);
    assertThat(RowCsv.freeze(plan,bytes(csv),choices).rows().better()).isEmpty();
    String optional="X;Y;Z\n1;;link\n2;b;link\n3;c;out\n";
    var linked=basis(optional,";","X");
    step(linked,"Y");
    step(linked,"Z");
    assertThat(RowCsv.freeze(linked,bytes(optional),choices).rows().better()).isEmpty();
  }

  @Test void copiesShareTheFateOfTheFirst() {
    String csv="codice;via\n1;\n1;\n2;a\n";
    var basis=basis(csv,";","codice");
    step(basis,"via");
    assertThat(rows(basis,csv,guaranteed("codice"))).containsExactly("!NODE_KEY_MISSING","!NODE_KEY_MISSING","all");
    // Two copies of a record whose linked object is also of another record.
    String shared="codice;via\n1;a\n1;a\n2;a\n3;b\n";
    var linked=basis(shared,";","codice");
    step(linked,"via");
    assertThat(rows(linked,shared,guaranteed("codice"))).containsExactly("!KEY_REPEATED","!KEY_REPEATED","!KEY_REPEATED","all");
  }

  @Test void identicalQuestionsKeepPlanOrderEvenWhenTheSecondGroupAppearsFirst() {
    String csv="codice;altro;tipo\n1;x;b\n1;x;b\n2;y;a\n2;y;a\n3;z;a\n";
    var plan=basis(csv,";","codice");
    var second=group(plan).deepCopy().put("id","second");
    second.putArray("when").addObject().put("field","tipo").putArray("in").add("b");
    second.putArray("key").add("altro");
    ((ArrayNode)plan.at("/plan/groups")).add(second);
    var questions=RowCsvFiles.freeze(plan,bytes(csv)).rows().questions(8);
    assertThat(questions).extracting(RowCsvRows.Question::key).containsExactly(List.of("codice"),List.of("altro"));
  }

  @Test void aRowLetInByAChoiceIsCheckedForItsLinkedObject() {
    String csv="codice;via\n1;a\n1;b\n2;b\n3;c\nTOTALE;\n";
    var basis=basis(csv,";","codice");
    step(basis,"via");
    // The conflict belongs to the step, independently of the reason assigned to each row.
    var frozen=RowCsvFiles.freeze(basis,bytes(csv));
    assertThat(RowCsvFiles.outcome(frozen)).containsExactly("!KEY_REPEATED","!KEY_REPEATED","all","all","!NODE_KEY_MISSING");
    var cached=new RowCsvReading(frozen,bytes(csv).length,true).frozen();
    for (var read:List.of(frozen,cached)) {
      assertThat(read.issues()).containsExactly("NODE_KEY_REPEATED");
      assertThatThrownBy(()->RowCsv.keys(basis,read,false)).hasMessage("NODE_KEY_REPEATED");
    }
    var choice=without(0,4);
    assertThat(rows(basis,csv,choice)).containsExactly("!NOT_A_RECORD","!KEY_REPEATED","!KEY_REPEATED","all","!NOT_A_RECORD");
    assertThat(rows(basis,csv,choice)).isEqualTo(rows(basis,csv,choice));
    // The other way round the row enters.
    assertThat(rows(basis,csv,without(1,4))).containsExactly("all","!NOT_A_RECORD","all","all","!NOT_A_RECORD");
    assertThat(RowCsv.freeze(basis,bytes(csv),without(1,4)).issues()).isEmpty();
    for (var wrong:List.of(5,99)) assertThatThrownBy(()->rows(basis,csv,without(wrong))).hasMessage(RowCsvChoices.INVALID);
  }

  @Test void aBetterKeyOrAnOptionalLinkIsCountedOnTheWholeFile() {
    var csv=register(true);
    var good=RowCsvFiles.freeze(basis(csv,";","codice"),bytes(csv));
    assertThat(good.rows().better()).isEmpty();
    var wrong=RowCsvFiles.freeze(basis(csv,";","quartiere"),bytes(csv));
    assertThat(wrong.rows().better()).singleElement().satisfies(better->{
      assertThat(better.code()).isEqualTo("KEY_UNIQUENESS_OR_MINIMALITY");
      assertThat(better.message()).contains("«quartiere» entrano 0 righe su 301","«codice» ne entrerebbero 293");
    });
    // Three good rows and four that wait, and no other column would do better.
    String few="codice;nome\n1;a\n2;a\n3;b\n4;b\n4;c\n5;d\n5;d\n";
    assertThat(RowCsvFiles.freeze(basis(few,";","codice"),bytes(few)).rows().better()).isEmpty();

    String links="codice;via;civico\n1;a;1\n2;;\n3;;\n4;b;\n";
    var basis=basis(links,";","codice");
    var step=step(basis,"via","civico");
    assertThat(RowCsvFiles.freeze(basis,bytes(links)).rows().better()).singleElement().satisfies(better->{
      assertThat(better.code()).isEqualTo("KEY_INCOMPLETE");
      assertThat(better.message()).startsWith("In 2 righe");
    });
    step.put("optionalKey",true);
    assertThat(RowCsvFiles.freeze(basis,bytes(links)).rows().better()).isEmpty();
  }

  private static JsonNode told(JsonNode basis,String csv,RowCsvChoices choices) {
    var rows=RowCsv.freeze(basis,bytes(csv),choices).rows();
    return RowCsvRowOutcome.of(basis.get("plan"),rows);
  }

  private static JsonNode refused(JsonNode basis,String csv) {
    var rows=RowCsv.freeze(basis,bytes(csv),RowCsvChoices.NONE).rows();
    var better=rows.better().stream().map(RowCsvRows.Better::question).toList();
    return RowCsvRowOutcome.of(RowCsvRows.counts(basis.get("plan"),rows.outcome()),better,better.size());
  }

  /** The examples are what this code answers: MCP copies them in its own tests. */
  @Test void theExamplesOfTheContractAreTheAnswersOfThisCode() throws Exception {
    var out=JSON.createObjectNode();
    String districts="codice;nome;quartiere\nF1;Fontana;Centro\nF2;Fontana;Centro\nF3;Fontana;Porto\nF4;Fontana;Porto\nF5;Pozzo;Colle\n";
    out.set("otherKey",refused(basis(districts,";","quartiere"),districts));
    String links="codice;via\nF1;a\nF2;\nF3;\nF4;b\n";
    var linked=basis(links,";","codice");
    var step=step(linked,"via");
    out.set("optionalLink",refused(linked,links));
    String twins="codice;nome\nF1;Fontana\nF1;Fontana\nF2;Pozzo\nF2;Pozzo\n";
    var copies=basis(twins,";","codice");
    out.set("allIdentical",told(copies,twins,RowCsvChoices.NONE));
    out.set("allIdenticalAnswered",told(copies,twins,guaranteed("codice")));
    String mixed="codice;nome;quartiere\nF1;Grande;Centro\nF2;Piccola;Centro\nF3;Nuova;Porto\nF3;Nuova;Porto\nF4;Vecchia;Porto\n"
        +"F4;Antica;Porto\nF5\n;Senza codice;Porto\nTOTALE;5;\n";
    var basis=basis(mixed,";","codice");
    out.set("inReview",told(basis,mixed,RowCsvChoices.NONE));
    out.set("inReviewAnswered",told(basis,mixed,new RowCsvChoices(new TreeSet<>(List.of(8)),Set.of(List.of("codice")))));
    out.set("approved",RowCsvRowOutcome.of(RowCsvRows.counts(basis.get("plan"),RowCsv.freeze(basis,bytes(mixed),RowCsvChoices.NONE).rows().outcome()),List.of(),0));
    assertThat(out.toPrettyString()).isEqualTo(JSON.readTree(Files.readAllBytes(Path.of("contracts/ouf.csv-row-outcome.v1/examples.json"))).toPrettyString());

    // Nothing of the file but the names of the columns, and each sum closes.
    for (var one:out) {
      assertThat(one.toString()).doesNotContain("F1","F3","F5","Fontana","Nuova","TOTALE");
      int sum=0;
      for (var part:List.of("entered","held","identicalCopies","notRecords","excluded")) sum+=one.get(part).asInt();
      assertThat(sum).isEqualTo(one.get("rows").asInt());
      int held=0;
      for (var reason:one.get("reasons")) held+=reason.get("count").asInt();
      assertThat(held).isEqualTo(one.get("held").asInt());
    }
    // What a question promises is what happens after the answer.
    assertThat(out.at("/otherKey/questions/0/no/entered").asInt()).isEqualTo(told(basis(districts,";","codice"),districts,RowCsvChoices.NONE).get("entered").asInt());
    step.put("optionalKey",true);
    assertThat(out.at("/optionalLink/questions/0/yes/entered").asInt()).isEqualTo(told(linked,links,RowCsvChoices.NONE).get("entered").asInt());
    assertThat(out.at("/allIdentical/questions/0/yes/entered")).isEqualTo(out.at("/allIdenticalAnswered/entered"));
    assertThat(out.at("/inReview/questions/0/no/entered")).isEqualTo(out.at("/inReview/entered"));
  }

  @Test void theContractIsClosedAndSaysTheSameCodes() throws Exception {
    var schema=JSON.readTree(Files.readAllBytes(Path.of("contracts/ouf.csv-row-outcome.v1/ouf.csv-row-outcome.v1.schema.json")));
    var one=JSON.readTree(Files.readAllBytes(Path.of("contracts/ouf.csv-row-outcome.v1/examples.json"))).get("inReview");
    for (var pair:List.of(List.of(schema,one),List.of(schema.at("/$defs/question"),one.at("/questions/0")),
        List.of(schema.at("/$defs/question/properties/yes"),one.at("/questions/0/yes")),
        List.of(schema.at("/properties/reasons/items"),one.at("/reasons/0")))) {
      assertThat(pair.getFirst().get("additionalProperties").asBoolean(true)).isFalse();
      assertThat(RowModel.strings(pair.getFirst().get("required"))).containsExactlyInAnyOrderElementsOf(
          pair.getLast().properties().stream().map(Map.Entry::getKey).toList());
      assertThat(pair.getFirst().get("properties").size()).isEqualTo(pair.getLast().size());
    }
    assertThat(schema.at("/properties/reasons/items/properties/code/enum")).isEqualTo(JSON.valueToTree(
        Arrays.stream(RowCsvRows.Code.values()).filter(code->code.held).map(Enum::name).toList()));
    assertThat(schema.at("/properties/questions/maxItems").asInt()).isEqualTo(RowCsvRowOutcome.QUESTIONS);
  }

  @Test void thePageAndTheContractCountAndAskTheSame() {
    String csv=THREE+"3;c;x\n3;c;y\n4\n;d;x\n";
    var basis=basis(csv,";","codice");
    for (var choices:List.of(RowCsvChoices.NONE,guaranteed("codice"),new RowCsvChoices(new TreeSet<>(List.of(1)),Set.of(List.of("codice"))))) {
      var page=new RowCsvSheet(basis,bytes(csv),choices).view();
      var told=told(basis,csv,choices);
      for (var part:List.of("rows","entered","held","excluded")) assertThat(told.get(part)).as(part).isEqualTo(page.get(part));
      for (var reason:told.get("reasons")) assertThat(page.at("/codes/!"+reason.get("code").asText())).isEqualTo(reason.get("count"));
      assertThat(told.get("questionCount").asInt()).isEqualTo(page.get("questions").size()).isOne();
      assertThat(told.at("/questions/0/rows")).isEqualTo(page.at("/questions/0/rows"));
      assertThat(told.at("/questions/0/groups")).isEqualTo(page.at("/questions/0/sets"));
      assertThat(told.at("/questions/0/confirmed")).isEqualTo(page.at("/questions/0/guaranteed"));
    }
  }

  @Test void theQuestionsAreLimitedAndTheirNumberIsNot() {
    var one=new RowCsvRows.Question("IDENTICAL_ROWS",List.of("codice"),null,2,1,false,true,new RowCsvRows.Answer("ONE_ROW_PER_GROUP",2),new RowCsvRows.Answer("ALL_HELD",1));
    var told=RowCsvRowOutcome.of(new RowCsvRows.Counts(1,1,0,Map.of()),Collections.nCopies(11,one),11);
    assertThat(told.get("questions")).hasSize(8);
    assertThat(told.get("questionCount").asInt()).isEqualTo(11);
    assertThat(told.get("reasons")).isEmpty();
  }

  @Test void onlyAQuoteOutOfPlaceRefusesTheFile() {
    for (var broken:Map.of("a;b\n1;x\n2;\"y\n3;z\n",3,"a;b\r\n1;\"x\r\ny\"\r\n2;\"y\"z\r\n",4).entrySet()) {
      var failure=catchThrowableOfType(IllegalArgumentException.class,()->new ManagedFileProfiler().csvV2(bytes(broken.getKey())));
      assertThat(failure).hasMessage("CSV con virgolette non chiuse alla riga "+broken.getValue());
      assertThat(ManagedProfileFailurePolicy.classify(failure,java.time.Duration.ZERO).retainedDetail()).isEqualTo(failure.getMessage());
    }
  }

  @ParameterizedTest @ValueSource(strings={"en-US","it-IT","fr-FR"})
  void theLineOfAQuoteIsWholeInALongFile(String locale) {
    var before=Locale.getDefault();
    try {
      Locale.setDefault(Locale.forLanguageTag(locale));
      var good=IntStream.rangeClosed(2,1501).mapToObj(i->i+";x").collect(Collectors.joining("\n","a;b\n","\n"));
      for (var row:List.of("9;\"y\n3;z\n","9;\"y\"z\n3;z\n"))
        assertThatThrownBy(()->new ManagedFileProfiler().csvV2(bytes(good+row))).hasMessage(CsvFormatAdapter.QUOTES+1502);
    } finally { Locale.setDefault(before); }
  }

  @Test void oneShortRowDoesNotChangeTheSeparator() {
    // Every other row has as many commas as the header: with the comma all of them would seem right.
    String csv="codice;cognome, nome;via\n1;Rossi, Mario;Roma\n2;Bianchi, Anna;Udine\n3;Verdi, Ugo\n4;Neri, Ida;Muggia\n";
    assertThat(new ManagedFileProfiler().csvV2(bytes(csv)).metadata()).containsEntry("delimiter",";").containsEntry("columns",3)
        .containsEntry("rows",4);
    // Nor does a quote out of place: read with the comma it would be a letter, and nobody would know of it.
    assertThatThrownBy(()->new ManagedFileProfiler().csvV2(bytes(csv.replace("Verdi, Ugo","\"Verdi\", Ugo;Gorizia"))))
        .hasMessage(CsvFormatAdapter.QUOTES+4);
  }

  @Test void theSeparatorIsTheOneThatReadsMoreRows() {
    // The header has as many of both. Every data row has one of the two, and one row is short.
    var rows=IntStream.range(0,20).mapToObj(i->i+",v"+i).collect(Collectors.joining("\n","a,b;c\n","\nsolo\n"));
    assertThat(new ManagedFileProfiler().csvV2(bytes(rows)).metadata()).containsEntry("delimiter",",").containsEntry("rows",21);
    var other=IntStream.range(0,20).mapToObj(i->i+";v"+i).collect(Collectors.joining("\n","a,b;c\n","\nsolo\n"));
    assertThat(new ManagedFileProfiler().csvV2(bytes(other)).metadata()).containsEntry("delimiter",";").containsEntry("rows",21);
  }

  @Test void choicesKeepOneFormAndForgetTheAnswerOfAnotherKey() {
    var choices=new RowCsvChoices(new TreeSet<>(List.of(5,2)),Set.of(List.of("b","a"),List.of("codice")));
    assertThat(canonical(choices.json())).isEqualTo("{\"guaranteed\":[[\"b\",\"a\"],[\"codice\"]],\"notRecords\":[2,5]}");
    assertThat(RowCsvChoices.parse(choices.json())).isEqualTo(choices);
    String csv="codice;nome\n1;a\n";
    assertThat(choices.of(basis(csv,";","codice"))).isEqualTo(new RowCsvChoices(new TreeSet<>(List.of(2,5)),Set.of(List.of("codice"))));
    assertThat(choices.of(basis(csv,";","nome")).guaranteed()).isEmpty();
  }

  @Test void aLargeFileWithAThousandRowsOutIsNotSlower() {
    for (String key:List.of("codice","sempre")) {
      long good=time(large(false),key),bad=time(large(true),key);
      System.out.printf("ROWS_TIMING key=%s good=%d ms held=%d ms%n",key,good/1_000_000,bad/1_000_000);
      assertThat(bad).isLessThan(good*3+2_000_000_000L);
    }
  }

  private static String large(boolean defects) {
    var csv=new StringBuilder("codice;nome;note;quartiere;sempre\n");
    for (int i=0;i<100_000;i++) {
      if (defects && i%100==0) csv.append(i%200==0?";Vuota;x;Q1;s\n":"C1;Ripetuta "+i+";x;Q1;s\n");
      else csv.append('C').append(i).append(";Nome ").append(i).append(";Nota ").append(i%5000).append(";Q").append(i%40).append(";s\n");
    }
    return csv.toString();
  }

  private long time(String csv,String key) {
    var basis=basis(csv,";",key);
    long best=Long.MAX_VALUE;
    for (int i=0;i<4;i++) {
      long start=System.nanoTime();
      var frozen=RowCsvFiles.freeze(basis,bytes(csv));
      best=Math.min(best,System.nanoTime()-start);
      assertThat(frozen.asset().get("rowGroups")).hasSize(100_000);
    }
    return best;
  }
}
