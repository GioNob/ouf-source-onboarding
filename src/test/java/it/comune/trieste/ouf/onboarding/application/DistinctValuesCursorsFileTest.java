package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.nio.file.*;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DistinctValuesCursorsFileTest {
  @Test void theKeyMayArriveLaterAndNoPageIsAcceptedMeanwhile(@TempDir Path directory) throws Exception {
    var file=directory.resolve("cursor");
    var cursors=new DistinctValuesCursors(new ObjectMapper(),file.toString(),Duration.ofMinutes(5));
    var scope=new DistinctValuesCursors.Scope("tenant","subject",UUID.randomUUID(),UUID.randomUUID(),"hash");
    var position=new DistinctValuesCursors.Position(0,1,2,cursors.deadline());
    assertThatThrownBy(()->cursors.issue(scope,position)).isInstanceOfSatisfying(DomainFailure.class,f->{
      assertThat(f.status().value()).isEqualTo(503);
      assertThat(f.code()).isEqualTo("ONB_CONFIGURATION_WAIT");
      assertThat(f.properties()).containsEntry("retryAfter",60);
    });
    Files.writeString(file,"ab".repeat(32));
    var token=cursors.issue(scope,position);
    assertThat(cursors.verify(token,scope)).isEqualTo(position);
    Files.delete(file);
    assertThatThrownBy(()->cursors.verify(token,scope)).isInstanceOfSatisfying(DomainFailure.class,
        f->assertThat(f.code()).isEqualTo("ONB_CONFIGURATION_WAIT"));
    Files.writeString(file,"SENTINEL");
    assertThatThrownBy(()->cursors.verify(token,scope)).isInstanceOfSatisfying(DomainFailure.class,f->{
      assertThat(f.code()).isEqualTo("ONB_CONFIGURATION_INVALID");
      assertThat(f.toString()).doesNotContain("SENTINEL",file.toString());
    });
    Files.writeString(file,"cd".repeat(32));
    assertThatThrownBy(()->cursors.verify(token,scope)).isInstanceOfSatisfying(DomainFailure.class,
        f->assertThat(f.code()).isEqualTo("ONB_DISTINCT_VALUES_CURSOR_INVALID"));
  }
}
