package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import org.junit.jupiter.api.Test;

class RowCsvReaderProofsTest {
  private final Path dir=Path.of("contracts/ouf.csv-reader-proofs.v1");
  private final ObjectNode vector=parse(Files.readAllBytes(dir.resolve("01.json")));

  RowCsvReaderProofsTest() throws Exception {}

  private RowCsvReaderProofs scan(String csv) {
    var s=vector.get("source");
    return RowCsv.prove(s.path("sourceId").asText(),s.get("unitProfileRef"),"1",";",csv.getBytes(UTF_8),RowCsvReaderProofs.V1);
  }

  @Test void sharedVectorAndHistoricalSource() throws Exception {
    var csv=vector.path("csv").asText();
    var proofs=scan(csv);
    var s=proofs.source();
    assertThat(s).isEqualTo(vector.get("source"));
    assertThat(canonical(RowCsv.source(s.path("sourceId").asText(),s.get("unitProfileRef"),"1",";",csv.getBytes(UTF_8))))
        .isEqualTo(canonical(s));
    assertThat(proofs.full()).isEqualTo(vector.get("proofs"));
    assertThat(proofs.transport()).isEqualTo(vector.get("transport"));
    assertThat(hash(proofs.full())).isEqualTo(vector.path("fullHash").asText());
    assertThat(hash(proofs.transport())).isEqualTo(vector.path("proofHash").asText());
    assertThat(Files.readString(dir.resolve("vectors/01-intero-data.csv"))).isEqualTo(csv);
    for (String name:java.util.List.of("source","proofs","transport"))
      assertThat(parse(Files.readAllBytes(dir.resolve("vectors/01-"+name+".json")))).isEqualTo(vector.get(name));
    var hashes=parse(Files.readAllBytes(dir.resolve("impronte.json")));
    assertThat(hashes.get("profileHash").asText()).isEqualTo(hash(s));
    assertThat(hashes.get("schemaHash")).isEqualTo(s.get("schemaHash"));
    assertThat(hashes.get("fileHash")).isEqualTo(s.at("/observed/fileHash"));
    assertThat(hashes.get("fullHash")).isEqualTo(vector.get("fullHash"));
    assertThat(hashes.get("proofHash")).isEqualTo(vector.get("proofHash"));
    for (var c:proofs.transport().get("columns"))
      assertThat(hashes.path("columnHashes").get(c.get("ordinal").intValue())).isEqualTo(c.get("columnHash"));
    var bom=scan("\ufeff"+csv).full();
    assertThat(bom.get("columns")).isEqualTo(proofs.full().get("columns"));
    assertThat(bom.get("fileHash")).isNotEqualTo(proofs.full().get("fileHash"));
  }

  @Test void theSecondContractHasItsOwnSharedVector() throws Exception {
    var next=Path.of("contracts",RowCsvReaderProofs.V2);
    ObjectNode v=parse(Files.readAllBytes(next.resolve("01.json")));
    var s=v.get("source");
    var proofs=RowCsv.prove(s.path("sourceId").asText(),s.get("unitProfileRef"),"1",";",v.get("csv").asText().getBytes(UTF_8),
        RowCsvReaderProofs.V2);
    assertThat(proofs.source()).isEqualTo(s);
    assertThat(proofs.full()).isEqualTo(v.get("proofs"));
    assertThat(proofs.transport()).isEqualTo(v.get("transport"));
    assertThat(hash(proofs.full())).isEqualTo(v.get("fullHash").asText());
    assertThat(hash(proofs.transport())).isEqualTo(v.get("proofHash").asText());
    // The first contract did not move: same bytes, and the same file still gives the same proof.
    assertThat(Files.readAllBytes(next.resolve("vectors/v1-01.json"))).isEqualTo(Files.readAllBytes(dir.resolve("01.json")));
  }

  private static java.util.stream.Stream<ObjectNode> dates() throws Exception {
    var all=parse(Files.readAllBytes(Path.of("contracts",RowCsvReaderProofs.V2,"vectors/date.json")));
    assertThat(all.get("vectors")).hasSize(28);
    return java.util.stream.StreamSupport.stream(all.get("vectors").spliterator(),false)
        .map(v->((ObjectNode)v).set("profileHash",all.get("profileHash")));
  }

  @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.MethodSource("dates")
  void sharedDateVector(ObjectNode v) {
    var contract=RowCsvReaderProofs.contract(RowCsvReaderProofs.V2);
    var column=new RowCsvReaderProofs.Column(contract);
    var csv=new StringBuilder("a;b\n");
    for (var cell:v.get("cells")) {
      column.accept(cell.textValue());
      csv.append('"').append(cell.textValue()).append("\";x\n");
    }
    var full=column.result(0);
    assertThat(full).isEqualTo(v.get("proofsColumn"));
    var redacted=RowCsvReaderProofs.redact(contract,v.get("profileHash"),full.deepCopy());
    assertThat(redacted).isEqualTo(v.get("transportColumn"));
    var s=vector.get("source");
    var scanned=RowCsv.prove(s.path("sourceId").asText(),s.get("unitProfileRef"),"1",";",csv.toString().getBytes(UTF_8),
        RowCsvReaderProofs.V2);
    assertThat(scanned.full().at("/columns/0")).isEqualTo(full);

    String complete=v.path("completeReader").textValue();
    for (var reader:RowCsvReaderProofs.Reader.values()) {
      org.assertj.core.api.ThrowableAssert.ThrowingCallable check=()->RowCsvReaderBinding.eligible(redacted,reader,
          "http://www.w3.org/2001/XMLSchema#"+(reader==RowCsvReaderProofs.Reader.INTEGER_V1?"integer":"date"));
      if (reader.name().equals(complete)) assertThatCode(check).doesNotThrowAnyException();
      else assertThatThrownBy(check).isInstanceOf(IllegalArgumentException.class);
    }
    boolean date=complete!=null && complete.startsWith("DATE_");
    boolean doubt=date && redacted.path(complete).path("ambiguousCount").asInt()>0;
    assertThat(!date?"NO":doubt?"DUBBIA":"CERTA").isEqualTo(v.get("class").asText());
    for (int i=0;i<v.get("cells").size();i++) {
      String value=CellWhitespace.trim(v.get("cells").get(i).textValue());
      var expected=v.get("dates").get(i);
      for (var reader:RowCsvReaderProofs.Reader.values()) if (reader!=RowCsvReaderProofs.Reader.INTEGER_V1)
        assertThat(java.util.Objects.toString(reader.date(value),null))
            .isEqualTo(reader.name().equals(expected.path("reader").asText())?expected.get("value").asText():null);
    }
  }

  @Test void theTwoContractsNeverMix() throws Exception {
    ObjectNode v=parse(Files.readAllBytes(Path.of("contracts",RowCsvReaderProofs.V2,"01.json")));
    var source=(ObjectNode)v.get("source");
    var changes=new java.util.LinkedHashMap<String,java.util.function.Consumer<ObjectNode>>();
    changes.put("second declared as first",p->p.put("contract",RowCsvReaderProofs.V1));
    changes.put("unknown contract",p->p.put("contract","ouf.csv-reader-proofs.unknown"));
    changes.put("one key only",p->((ObjectNode)p.at("/columns/4")).remove("DATE_DMY_DASH_V1"));
    changes.put("no counter",p->((ObjectNode)p.at("/columns/4/DATE_DMY_V1")).remove("ambiguousCount"));
    changes.put("counter over the valid ones",p->((ObjectNode)p.at("/columns/5/DATE_DMY_V1")).put("ambiguousCount",
        p.at("/columns/5/DATE_DMY_V1/validCount").intValue()+1));
    changes.put("doubt with a day after the 12th",p->((ObjectNode)p.at("/columns/4/DATE_DMY_V1")).put("ambiguousCount",1));
    changes.put("dates in their original form",p->((ObjectNode)p.at("/columns/4/DATE_DMY_V1")).put("min","22/10/1999"));
    changes.put("two readers for one value",p->((ObjectNode)p.at("/columns/4")).set("DATE_DMY_DASH_V1",p.at("/columns/4/DATE_DMY_V1").deepCopy()));
    changes.forEach((name,change)->{
      var p=v.get("proofs").<ObjectNode>deepCopy();
      change.accept(p);
      assertThatThrownBy(()->RowCsvReaderProofs.project(source,p)).as(name).hasMessage("CSV_READER_PROOF_INVALID");
    });
    var old=vector.get("proofs").<ObjectNode>deepCopy().put("contract",RowCsvReaderProofs.V2);
    assertThatThrownBy(()->RowCsvReaderProofs.project((ObjectNode)vector.get("source"),old)).hasMessage("CSV_READER_PROOF_INVALID");
    assertThatThrownBy(()->RowCsv.prove("x",source.get("unitProfileRef"),"1",";","a\n1\n".getBytes(UTF_8),"ouf.csv-reader-proofs.unknown"))
        .hasMessage("CSV_READER_PROOF_INVALID");
  }

  private static final RowCsvReaderProofs.PartialRule RULE=new RowCsvReaderProofs.PartialRule(990,100);

  private static ObjectNode third(String name) throws Exception {
    // Some refused documents carry a decimal, that the strict reader of the owner does not accept.
    return (ObjectNode)JSON.readTree(Files.readAllBytes(Path.of("contracts",RowCsvReaderProofs.V3,name)));
  }

  @Test void theThirdContractHasItsOwnSharedVector() throws Exception {
    var v=third("01.json");
    var s=v.get("source");
    var bytes=v.get("csv").asText().getBytes(UTF_8);
    var proofs=RowCsv.prove(s.path("sourceId").asText(),s.get("unitProfileRef"),"1",";",bytes,RowCsvReaderProofs.V3,RULE);
    assertThat(proofs.source()).isEqualTo(s);
    assertThat(proofs.full()).isEqualTo(v.get("proofs"));
    assertThat(proofs.transport()).isEqualTo(v.get("transport"));
    assertThat(hash(proofs.full())).isEqualTo(v.get("fullHash").asText());
    assertThat(hash(proofs.transport())).isEqualTo(v.get("proofHash").asText());
    assertThat(third("vectors/v2-01.json")).isEqualTo(parse(Files.readAllBytes(Path.of("contracts",RowCsvReaderProofs.V2,"01.json"))));
    // The rule belongs to the third contract only, and that contract always needs it.
    assertThatThrownBy(()->RowCsv.prove("x",s.get("unitProfileRef"),"1",";",bytes,RowCsvReaderProofs.V3)).hasMessage("CSV_READER_PROOF_INVALID");
    assertThatThrownBy(()->RowCsv.prove("x",s.get("unitProfileRef"),"1",";",bytes,RowCsvReaderProofs.V2,RULE)).hasMessage("CSV_READER_PROOF_INVALID");
  }

  private static java.util.stream.Stream<ObjectNode> partial() throws Exception {
    var all=third("vectors/partial.json");
    assertThat(all.get("vectors")).hasSize(78);
    return java.util.stream.StreamSupport.stream(all.get("vectors").spliterator(),false)
        .map(v->((ObjectNode)v).set("profileHash",all.get("profileHash")));
  }

  @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.MethodSource("partial")
  void sharedPartialVector(ObjectNode v) {
    var contract=RowCsvReaderProofs.contract(RowCsvReaderProofs.V3);
    var rule=new RowCsvReaderProofs.PartialRule(v.at("/partialRule/minReadablePerMille").intValue(),v.at("/partialRule/minValues").intValue());
    var column=new RowCsvReaderProofs.Column(contract);
    for (var run:v.get("runs")) for (int i=0;i<run.get(1).intValue();i++) column.accept(run.get(0).textValue());
    var full=column.result(0,rule);
    assertThat(full).isEqualTo(v.get("proofsColumn"));
    assertThat(full.get("partial")).isEqualTo(v.get("partial"));
    var redacted=RowCsvReaderProofs.redact(contract,v.get("profileHash"),full.deepCopy());
    assertThat(redacted).isEqualTo(v.get("transportColumn"));
    String expected=v.path("reader").textValue();
    for (var reader:RowCsvReaderProofs.Reader.values()) {
      org.assertj.core.api.ThrowableAssert.ThrowingCallable check=()->RowCsvReaderBinding.eligible(redacted,reader,
          "http://www.w3.org/2001/XMLSchema#"+(reader==RowCsvReaderProofs.Reader.INTEGER_V1?"integer":"date"));
      if (reader.name().equals(expected)) assertThatCode(check).doesNotThrowAnyException();
      else assertThatThrownBy(check).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"19,1,true","18,1,false","94,1,true","95,5,true","94,6,false"})
  void theDefaultThresholdAtItsEdges(int valid,int invalid,boolean typed) throws Exception {
    var defaults=new java.util.HashMap<String,Integer>();
    for(String name:java.util.List.of("partialPerMille","partialValues")) {
      var text=RowCsvPractice.class.getDeclaredField(name).getAnnotation(org.springframework.beans.factory.annotation.Value.class).value();
      defaults.put(name,Integer.valueOf(text.replaceAll(".*:(\\d+)}","$1")));
      // The same number in the settings of the installation.
      assertThat(Files.readString(Path.of("src/main/resources/application.yml")))
          .containsPattern(java.util.regex.Pattern.quote(text.replaceAll(".*row-model\\.(.*):\\d+}","$1"))+": \\$\\{[A-Z_]+:"+defaults.get(name)+"}");
    }
    var column=new RowCsvReaderProofs.Column(RowCsvReaderProofs.contract(RowCsvReaderProofs.V3));
    for(int i=0;i<valid;i++) column.accept("2019-03-"+(13+i%15));
    for(int i=0;i<invalid;i++) column.accept("2019-13-45");
    assertThat(column.result(0,new RowCsvReaderProofs.PartialRule(defaults.get("partialPerMille"),defaults.get("partialValues")))
        .get("partial").asBoolean()).isEqualTo(typed);
  }

  @Test void aProofChangedAfterwardsIsNeverRestored() throws Exception {
    var v=third("01.json");
    var second=third("vectors/v2-01.json");
    int seen=0;
    for (var bad:third("vectors/partial.json").get("negative")) {
      var origin=bad.get("document").asText().startsWith("v2")?second:v;
      // The owner restores only P: a change that exists only in S has no counterpart here.
      ObjectNode p=origin.get("proofs").deepCopy();
      boolean relevant=true;
      for (var change:bad.get("change")) {
        var path=new java.util.ArrayList<String>();
        change.get("path").forEach(k->path.add(k.asText()));
        String last=path.removeLast();
        if ("columnHash".equals(last)) { relevant&=bad.get("change").size()>1; continue; }
        var parent=(ObjectNode)p.at(path.isEmpty()?"":"/"+String.join("/",path));
        if (change.has("value")) parent.set(last,change.get("value")); else parent.remove(last);
      }
      if (!relevant) continue;
      seen++;
      var name=bad.get("name").asText();
      if ("SCHEMA".equals(bad.get("rejectedBy").asText()))
        assertThatThrownBy(()->RowCsvReaderProofs.project((ObjectNode)origin.get("source"),p)).as(name).isInstanceOf(IllegalArgumentException.class);
      else assertThatThrownBy(()->{
        var projected=RowCsvReaderProofs.project((ObjectNode)origin.get("source"),p);
        if (!hash(projected.transport()).equals(origin.get("proofHash").asText())) throw new IllegalArgumentException("CSV_READER_PROOF_INVALID");
      }).as(name).hasMessage("CSV_READER_PROOF_INVALID");
    }
    assertThat(seen).isEqualTo(37);
    // The counts alone already deny these two.
    for (int column:new int[]{4,6}) {
      ObjectNode p=v.get("proofs").deepCopy();
      ((ObjectNode)p.at("/columns/"+column)).put("partial",true);
      assertThatThrownBy(()->RowCsvReaderProofs.project((ObjectNode)v.get("source"),p)).hasMessage("CSV_READER_PROOF_INVALID");
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={RowCsvReaderProofs.V2,RowCsvReaderProofs.V3})
  void theWidestFileFitsTheLimitsOfItsContract(String contract) {
    var csv=new StringBuilder("a0");
    for (int i=1;i<512;i++) csv.append(";a").append(i);
    csv.append('\n');
    for (int row=0;row<3906;row++) {
      // Every counter grows, and so does every extreme. The first column keeps the blank rows alive.
      String cell=switch(row) {
        case 0 -> "9".repeat(256);
        case 1 -> "-"+"9".repeat(256);
        case 2 -> "2026-04-03";
        case 3 -> "03/04/2026";
        case 4 -> "03-04-2026";
        default -> row<1010?"":row<2020?" ":row<3030?"9999999999":"01";
      };
      csv.append(cell.isBlank()?"1":cell).append((";"+cell).repeat(511)).append('\n');
    }
    var s=vector.get("source");
    var p=RowCsv.prove(s.path("sourceId").asText(),s.get("unitProfileRef"),"1",";",csv.toString().getBytes(UTF_8),contract,
        contract.equals(RowCsvReaderProofs.V3)?RULE:null);
    assertThat(canonical(p.full()).length()).isBetween(512*1024+1,1024*1024);
    assertThat(canonical(p.transport()).length()).isLessThanOrEqualTo(256*1024);
  }

  @Test void countsEveryLogicalOccurrenceAcrossExcludedGroups() {
    var p=scan("a;b\n"+"7;x\n".repeat(9999)+"bad;\"a\nb\"\n");
    assertThat(p.full().at("/columns/0/INTEGER_V1/invalidCount").intValue()).isOne();
    assertThat(p.full().at("/columns/0/INTEGER_V1/validCount").intValue()).isEqualTo(9999);
    var q=scan("a;b\n;x\n\u00a0;x\n ;x\nNULL;x\n 12 ;x\n").full().at("/columns/0");
    assertThat(q.path("blankCount").intValue()).isEqualTo(2);
    assertThat(q.path("nullCount").intValue()).isOne();
    assertThat(q.at("/INTEGER_V1/invalidCount").intValue()).isOne();
  }

  @Test void limitsAndFullCoverageApplyBeforeGroupSelection() {
    var header=java.util.stream.IntStream.range(0,512).mapToObj(i->"f"+i)
        .collect(java.util.stream.Collectors.joining(";"));
    assertThat(scan(header+"\n"+"1;".repeat(511)+"1").transport().path("columns").size()).isEqualTo(512);
    assertThatThrownBy(()->scan(header+";extra\n"+"1;".repeat(512)+"1")).hasMessage("CSV_READER_LIMIT");
    for (String value:java.util.List.of("0012","+0012","-00","9".repeat(257),"bad","2147483648")) {
      var column=scan("a;b\n1;kept\n"+value+";excluded").transport().at("/columns/0");
      assertThatThrownBy(()->RowCsvReaderBinding.eligible(column,RowCsvReaderProofs.Reader.INTEGER_V1,"http://www.w3.org/2001/XMLSchema#int"))
          .hasMessage(value.length()>256?"CSV_READER_LIMIT":value.contains("00")?"CSV_READER_LEADING_ZERO":"CSV_READER_BINDING_MISMATCH");
      if ("2147483648".equals(value))
        RowCsvReaderBinding.eligible(column,RowCsvReaderProofs.Reader.INTEGER_V1,"http://www.w3.org/2001/XMLSchema#integer");
    }
  }

  @Test void closedDocumentsAndFrozenBytes() {
    var proofs=scan(vector.path("csv").asText());
    var source=proofs.source();
    var changed=scan(vector.path("csv").asText().replace("42","43"));
    assertThatThrownBy(()->RowCsvReaderProofs.project(changed.source(),proofs.full())).hasMessage("CSV_READER_PROOF_MISMATCH");
    for (String field:java.util.List.of("ordinal","nullCount","blankCount","nonNullCount","unknown")) {
      var p=proofs.full().deepCopy();
      ((ObjectNode)p.at("/columns/0")).put(field,"1");
      assertThatThrownBy(()->RowCsvReaderProofs.project(source,p)).hasMessage("CSV_READER_PROOF_INVALID");
    }
    var p=proofs.full().deepCopy();
    ((ObjectNode)p.at("/columns/1")).put("ordinal",0);
    assertThatThrownBy(()->RowCsvReaderProofs.project(source,p)).hasMessage("CSV_READER_PROOF_INVALID");
  }

  @Test void realTypedPlanUsesHistoricalSchemaAndRechecksEveryByte() throws Exception {
    var old=parse(Files.readAllBytes(Path.of("contracts/row-qualification/csv-practice.json")));
    ObjectNode basis=old.at("/rounds/0/proposal/basis").deepCopy();
    var pin=(ObjectNode)old.get("pin");
    var bytes="sigla;titolo\nA;12\nB;42\n".getBytes(UTF_8);
    var p=RowCsv.prove(pin.get("sourceId").asText(),pin.get("unitProfileRef"),"1",";",bytes,RowCsvReaderProofs.V1);
    basis.set("source",p.source());
    pin.put("profileHash",hash(p.source())).set("fileHash",p.full().get("fileHash"));
    pin.set("typedColumns",p.marker());
    var leaf=(ObjectNode)basis.at("/plan/leaves/1");
    leaf.put("reader","INTEGER_V1").putArray("evidenceRefs").add("file").add("csv-typed-v1").add("assessment-1").add("reader-1");
    var evidence=basis.withArray("evidence");
    ((ObjectNode)evidence.get(0)).set("detail",p.full().get("fileHash"));
    evidence.addObject().put("id","csv-typed-v1").put("kind","DECLARED").put("ref",RowCsvReaderProofs.V1)
        .put("detail",hash(p.transport()));
    evidence.addObject().put("id","assessment-1").put("kind","DECLARED").put("ref","urn:receipt").put("detail",hash(leaf));
    evidence.addObject().put("id","reader-1").put("kind","DECLARED").put("ref","http://www.w3.org/2001/XMLSchema#int")
        .set("detail",p.transport().at("/columns/1/columnHash"));
    var draft=RowDraft.first(java.util.UUID.fromString(basis.path("analysisId").asText()),pin,p.source(),basis,null);
    RowDraft.readers(draft,p);
    RowCsv.freeze(draft,bytes,RowCsvChoices.NONE,null,true,null);
    bytes[bytes.length-2]='3';
    assertThatThrownBy(()->RowCsv.freeze(draft,bytes,RowCsvChoices.NONE,null,true,null)).hasMessage("CSV_HASH");
  }

  @Test void typedColumnsAndVerifiedVocabularyShareOneDraft() throws Exception {
    var exchange=parse(Files.readAllBytes(Path.of("contracts/ouf.codelist-exchange.v1/vectors.json")));
    ObjectNode basis=exchange.at("/CHECK_I/request/body/evidence/model").deepCopy();
    // Reuse the verified rule in a first draft, before any THS change request.
    basis.remove("result");
    basis.put("revision",1).withObject("/plan").remove("change");
    ObjectNode pin=exchange.at("/PIN_CSV/response/body").deepCopy();
    var bytes="sigla;titolo;numero;data\nA;X-A;12;2026-03-01\nB;X-B;42;2026-03-02\n".getBytes(UTF_8);
    var proofs=RowCsv.prove(pin.get("sourceId").asText(),pin.get("unitProfileRef"),"1",";",bytes,RowCsvReaderProofs.V1);
    basis.set("source",proofs.source());
    pin.put("profileHash",hash(proofs.source())).set("fileHash",proofs.full().get("fileHash"));
    pin.set("typedColumns",proofs.marker());
    var evidence=basis.withArray("evidence");
    ((ObjectNode)evidence.get(0)).set("detail",proofs.full().get("fileHash"));
    evidence.addObject().put("id","csv-typed-v1").put("kind","DECLARED").put("ref",RowCsvReaderProofs.V1)
        .put("detail",hash(proofs.transport()));
    var leaves=basis.withArray("/plan/leaves");
    CodelistPractice.binding(leaves.get(1),basis.at("/plan/valueMaps/0"),basis.at("/catalog/publicationSetId"));
    for (int i=2;i<=3;i++) {
      var field=i==2?"numero":"data";
      ObjectNode leaf=leaves.get(0).deepCopy();
      leaf.put("field",field).put("reader",i==2?"INTEGER_V1":"DATE_ISO_V1");
      leaf.withObject("/target").put("role","PROPERTY").put("propertyIri","urn:fixture:"+field);
      leaf.putArray("evidenceRefs").add("file").add("csv-typed-v1").add("assessment-"+i).add("reader-"+i);
      leaves.add(leaf);
      evidence.addObject().put("id","assessment-"+i).put("kind","DECLARED").put("ref","urn:receipt:"+i).put("detail",hash(leaf));
      evidence.addObject().put("id","reader-"+i).put("kind","DECLARED").put("ref","http://www.w3.org/2001/XMLSchema#"+(i==2?"int":"date"))
          .set("detail",proofs.transport().at("/columns/"+i+"/columnHash"));
    }
    var draft=RowDraft.first(java.util.UUID.fromString(basis.path("analysisId").asText()),pin,proofs.source(),basis,null);
    assertThat(CodelistPractice.present(draft)).isTrue();
    RowDraft.readers(draft,proofs);
    RowCsv.freeze(draft,bytes,RowCsvChoices.NONE,null,true,null);
  }

  @Test void exactAndBounded() {
    var p=scan("a\n-2147483648\n2147483647\n-2147483649\n2147483648\n9223372036854775808\n-0\n+0012\n00\n-0012\n1e3\n1.0\n12,5\n");
    var i=p.full().at("/columns/0/INTEGER_V1");
    assertThat(i.path("outsideIntCount").intValue()).isEqualTo(3);
    assertThat(i.path("leadingZeroCount").intValue()).isEqualTo(3);
    assertThat(i.path("invalidCount").intValue()).isEqualTo(3);
    assertThat(i.path("min").asText()).isEqualTo("-2147483649");
    assertThat(i.path("max").asText()).isEqualTo("9223372036854775808");
    var big="9".repeat(256);
    assertThat(scan("x\n-"+big).full().at("/columns/0/INTEGER_V1/min").asText()).isEqualTo("-"+big);
    var over=scan("x\n1\n"+big+"9").full().at("/columns/0/INTEGER_V1");
    assertThat(over.path("overLimitCount").intValue()).isOne();
    assertThat(over.path("min").isNull() && over.path("max").isNull()).isTrue();
    var d=scan("a\n0001-01-01\n9999-12-31\n2024-02-29\n2023-02-29\n0000-01-01\n2024-04-31\n2024-2-3\n29/02/2024\n2024-02-29Z\n2024-02-29T00:00:00").full().at("/columns/0/DATE_ISO_V1");
    assertThat(d.path("validCount").intValue()).isEqualTo(3);
    assertThat(d.path("invalidCount").intValue()).isEqualTo(7);
  }
}
