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
    return RowCsv.prove(s.path("sourceId").asText(),s.get("unitProfileRef"),"1",";",csv.getBytes(UTF_8));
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
      assertThatThrownBy(()->RowCsvReaderBinding.eligible(column,"INTEGER_V1","http://www.w3.org/2001/XMLSchema#int"))
          .hasMessage(value.length()>256?"CSV_READER_LIMIT":value.contains("00")?"CSV_READER_LEADING_ZERO":"CSV_READER_BINDING_MISMATCH");
      if ("2147483648".equals(value))
        RowCsvReaderBinding.eligible(column,"INTEGER_V1","http://www.w3.org/2001/XMLSchema#integer");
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
    var p=RowCsv.prove(pin.get("sourceId").asText(),pin.get("unitProfileRef"),"1",";",bytes);
    basis.set("source",p.source());
    pin.put("profileHash",hash(p.source())).set("fileHash",p.full().get("fileHash"));
    pin.set("typedColumns",p.marker());
    var leaf=(ObjectNode)basis.at("/plan/leaves/1");
    leaf.put("reader","INTEGER_V1").putArray("evidenceRefs").add("file").add("csv-typed-v1").add("assessment-1").add("reader-1");
    var evidence=basis.withArray("evidence");
    ((ObjectNode)evidence.get(0)).set("detail",p.full().get("fileHash"));
    evidence.addObject().put("id","csv-typed-v1").put("kind","DECLARED").put("ref",RowCsvReaderProofs.CONTRACT)
        .put("detail",hash(p.transport()));
    evidence.addObject().put("id","assessment-1").put("kind","DECLARED").put("ref","urn:receipt").put("detail",hash(leaf));
    evidence.addObject().put("id","reader-1").put("kind","DECLARED").put("ref","http://www.w3.org/2001/XMLSchema#int")
        .set("detail",p.transport().at("/columns/1/columnHash"));
    var draft=RowDraft.first(java.util.UUID.fromString(basis.path("analysisId").asText()),pin,p.source(),basis,null);
    RowDraft.readers(draft,p);
    RowCsv.freeze(draft,bytes,null,true);
    bytes[bytes.length-2]='3';
    assertThatThrownBy(()->RowCsv.freeze(draft,bytes,null,true)).hasMessage("CSV_HASH");
  }

  @Test void typedColumnsAndVerifiedVocabularyShareOneDraft() throws Exception {
    var exchange=parse(Files.readAllBytes(Path.of("contracts/ouf.codelist-exchange.v1/vectors.json")));
    ObjectNode basis=exchange.at("/CHECK_I/request/body/evidence/model").deepCopy();
    // Reuse the verified rule in a first draft, before any THS change request.
    basis.remove("result");
    basis.put("revision",1).withObject("/plan").remove("change");
    ObjectNode pin=exchange.at("/PIN_CSV/response/body").deepCopy();
    var bytes="sigla;titolo;numero;data\nA;X-A;12;2026-03-01\nB;X-B;42;2026-03-02\n".getBytes(UTF_8);
    var proofs=RowCsv.prove(pin.get("sourceId").asText(),pin.get("unitProfileRef"),"1",";",bytes);
    basis.set("source",proofs.source());
    pin.put("profileHash",hash(proofs.source())).set("fileHash",proofs.full().get("fileHash"));
    pin.set("typedColumns",proofs.marker());
    var evidence=basis.withArray("evidence");
    ((ObjectNode)evidence.get(0)).set("detail",proofs.full().get("fileHash"));
    evidence.addObject().put("id","csv-typed-v1").put("kind","DECLARED").put("ref",RowCsvReaderProofs.CONTRACT)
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
    RowCsv.freeze(draft,bytes,null,true);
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
