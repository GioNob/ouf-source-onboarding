package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

class CsvChatAuthorityTest {
  private static final byte[] CSV="Codice,Quantita,Data\n001,49281,03/04/2026\n".getBytes(UTF_8);
  private final UUID practice=UUID.randomUUID();
  private final RowCsvReaderProofs proofs=RowCsv.prove("csv-"+practice,
      JSON.valueToTree(new SourceUnitProfiles.Reference(UUID.randomUUID(),1,"table:0",hash(JSON.createArrayNode())).asMap()),
      "1",",",CSV,RowCsvReaderProofs.V3,new RowCsvReaderProofs.PartialRule(950,10));

  private ObjectNode restored() throws Exception {
    var basis=ChatbotContractTest.typedBasis(proofs);
    RowCsvReaderBinding.restore(basis,proofs.source().deepCopy(),proofs);
    RowDraft.readers(basis,proofs);
    return basis;
  }

  private void compile(ObjectNode basis,String marker) {
    var approval=new RowCsvCompiler.Approval(practice,practice,practice,hash(proofs.source()),1,basis,null,null,
        "generation","staging",Instant.EPOCH,"test","1",marker,proofs.rule(),false,RowCsvChoices.NONE,null);
    RowCsvCompiler.check(approval,CSV,false);
  }

  @Test void onlyExactPublicSourceCanBeRestored() throws Exception {
    var wire=ChatbotContractTest.typedBasis(proofs);
    var source=wire.withObject("/source");
    source.putObject("observed").put("rowCount",1);
    assertThatThrownBy(()->RowCsvReaderBinding.restore(wire,proofs.source(),proofs)).hasMessage(RowCsvReaderProofs.MISMATCH);
    source.remove("observed");
    source.withObject("/projection/columns/Data").put("nullCount",0);
    assertThatThrownBy(()->RowCsvReaderBinding.restore(wire,proofs.source(),proofs)).hasMessage(RowCsvReaderProofs.MISMATCH);
  }

  @Test void choiceChecksPrivateReaderCountsAndOrdinal() throws Exception {
    var wire=ChatbotContractTest.typedBasis(proofs);
    var offers=ChatbotContractTest.typedOffers(wire);
    RowCsvMeanings.validate(wire,offers,proofs);
    var wrong=proofs.full().deepCopy();
    wrong.withObject("/columns/2/DATE_DMY_V1").put("validCount",0).put("invalidCount",1).put("ambiguousCount",0)
        .putNull("min").putNull("max");
    var other=RowCsvReaderProofs.project(proofs.source(),wrong);
    assertThatThrownBy(()->RowCsvMeanings.validate(wire,offers,other)).hasMessage(RowCsvReaderProofs.BINDING);
    wrong.withObject("/columns/2").put("ordinal",1);
    assertThatThrownBy(()->RowCsvReaderProofs.project(proofs.source(),wrong)).hasMessage(RowCsvReaderProofs.INVALID);
  }

  @Test void compilerRequiresOriginalProofAndRecountsTheFile() throws Exception {
    var basis=restored();
    var marker=hash(proofs.transport());
    compile(basis,marker);
    assertThatThrownBy(()->compile(basis,null)).hasMessage(RowCsvReaderProofs.MISMATCH);
    assertThatThrownBy(()->compile(basis,hash(CodelistChatProjection.csvSource(proofs.source(),proofs).get("readerProofs"))))
        .hasMessage(RowCsvReaderProofs.MISMATCH);
    basis.withObject("/source/observed").put("rowCount",2);
    assertThatThrownBy(()->compile(basis,marker)).hasMessage("CSV_COUNTS");
  }

  @Test void untypedCompilationNeverCoercesMissingCountsToZero() throws Exception {
    var basis=restored();
    basis.withArray("evidence").removeIf(e->!"file".equals(e.path("id").asText()));
    basis.withObject("/plan/leaves/2").put("reader","IDENTITY").putArray("evidenceRefs").add("file");
    compile(basis,null);
    var stats=basis.withObject("/source/observed/columns/Data");
    for (JsonNode value:List.of(JSON.nullNode(),JSON.getNodeFactory().textNode("0"),JSON.getNodeFactory().numberNode(0.1))) {
      stats.set("nullCount",value);
      assertThatThrownBy(()->compile(basis,null)).hasMessage("CSV_FREQUENCIES");
    }
    stats.put("nullCount",0).put("distinctCount",2);
    assertThatThrownBy(()->compile(basis,null)).hasMessage("CSV_FREQUENCIES");
  }

  @Test void storedCountsCannotBeNullAtReviewEvenWithoutReaders() {
    var source=proofs.source().deepCopy();
    RowModel.csv(source);
    source.withObject("/observed/columns/Data").putNull("nullCount");
    assertThatThrownBy(()->RowModel.csv(source)).hasMessage("CSV_COUNTS");
  }

  @Test void formatFailureNamesTheCheckWithoutEchoingTheRequest() {
    assertThat(RowRefusal.message(RowCsvReaderProofs.MISMATCH)).contains("profilo");
    var result=CodelistChatProjection.error(Map.of("code",RowCsvReaderProofs.MISMATCH,"next",Map.of("userMessage","49281")));
    assertThat(JSON.valueToTree(result).at("/next/userMessage").asText()).contains("profilo").doesNotContain("49281");
  }
}
