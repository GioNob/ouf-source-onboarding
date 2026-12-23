package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;
import java.nio.file.*;
import org.junit.jupiter.api.Test;

class RowCsvReaderBindingTest {
  private final Path dir=Path.of("contracts/ouf.csv-reader-proofs.v1");

  @Test void contextUsesDiscoveryAndMcpSnapshot() throws Exception {
    var fixture=parse(Files.readAllBytes(dir.resolve("vectors/02-binding.json")));
    var good=fixture.path("positive");
    var id=java.util.UUID.fromString(good.path("practiceRef").asText());
    var analysis=java.util.UUID.fromString(fixture.at("/basis/analysisId").asText());
    var batch=fixture.at("/discovery/analysisId").asText();
    RowCsvReaderBinding.check(good,id,batch,analysis,17);
    for (var bad:fixture.path("negative"))
      assertThatThrownBy(()->RowCsvReaderBinding.check(bad,id,batch,analysis,17))
          .hasMessage("CSV_READER_BINDING_MISMATCH");
  }
}
