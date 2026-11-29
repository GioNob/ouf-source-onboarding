package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@EnabledOnOs(OS.LINUX)
class SourceApiFileCustodyTest {
  @Test void aNewProcessReconcilesTheOriginalCommandFromTheSinglePrivateFile(@TempDir Path root) throws Exception {
    var first = UUID.randomUUID();
    var second = UUID.randomUUID();
    var value = UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII);
    var slot = "secret://fixture";
    var custody = new SourceApiFileCustody(root,"tenant");
    assertThat(custody.store("tenant",slot,first,value)).isEqualTo(slot);
    assertThat(Files.getPosixFilePermissions(root.resolve("fixture"))).isEqualTo(PosixFilePermissions.fromString("rw-------"));
    assertThat(((Number)Files.getAttribute(root.resolve("fixture"),"unix:nlink")).intValue()).isOne();
    var restarted = new SourceApiFileCustody(root,"tenant");
    assertThat(restarted.readReceipt("tenant",slot,first)).isEqualTo(slot);
    assertThatThrownBy(() -> restarted.readReceipt("tenant",slot,second)).hasMessage("ONB_API_CUSTODY_RECONCILIATION_REQUIRED");
    assertThat(restarted.store("tenant",slot,second,value)).isEqualTo(slot);
    assertThatThrownBy(() -> custody.readReceipt("tenant",slot,first)).hasMessage("ONB_API_CUSTODY_RECONCILIATION_REQUIRED");
  }
}
