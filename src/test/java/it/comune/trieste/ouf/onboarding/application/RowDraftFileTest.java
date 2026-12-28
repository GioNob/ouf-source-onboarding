package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.RowJson.*;
import static org.assertj.core.api.Assertions.*;

import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The file of the profiles is replaced while the service runs. */
class RowDraftFileTest {
  @TempDir Path dir;

  @Test void onlyAWholeFileCanSayThatAProfileHasChanged() throws Exception {
    var source=JSON.createObjectNode().put("sourceId","source").put("schemaVersion","1").put("schemaHash","schema");
    var catalog=JSON.createObjectNode().put("hash","catalog");
    var profile=source.deepCopy().put("tenant","tenant").put("catalogHash","catalog");
    var whole=JSON.createObjectNode();
    whole.putArray("profiles").add(profile);
    var file=dir.resolve("profiles.json");
    // Every call is that of a service just started: nothing is remembered.
    java.util.function.Supplier<Object> read=()->new RowDraft(file.toString()).profile("tenant",source,catalog);
    for (String content:new String[]{null,"",canonical(whole).substring(0,40)}) {
      if (content==null) Files.deleteIfExists(file); else Files.writeString(file,content);
      assertThatThrownBy(read::get).isInstanceOfSatisfying(DomainFailure.class,failure->{
        assertThat(failure.status().value()).isEqualTo(503);
        assertThat(failure.properties()).containsEntry("retryable",true);
      });
      Files.writeString(file,canonical(whole));
      assertThat(read.get()).isEqualTo(profile);
    }
    Files.writeString(file,"{\"profiles\":[]}");
    assertThatThrownBy(read::get).isInstanceOf(IllegalArgumentException.class).hasMessage("ROW_PROFILE_REQUIRED");
  }
}
