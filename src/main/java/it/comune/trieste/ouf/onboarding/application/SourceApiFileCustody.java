package it.comune.trieste.ouf.onboarding.application;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserDefinedFileAttributeView;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Writer for the provisioned Gateway credential volume. The file's command attribute moves atomically with its contents. */
@Component
@ConditionalOnProperty(name = "ouf.onboarding.source-api.custody-directory")
public class SourceApiFileCustody implements SourceApiCustody {
  private static final String RECEIPT = "ouf.source-credential-command";
  private static final LinkOption NO_LINK = LinkOption.NOFOLLOW_LINKS;
  private final Path directory;
  private final String tenant;

  SourceApiFileCustody(@Value("${ouf.onboarding.source-api.custody-directory}") Path directory,
      @Value("${ouf.onboarding.source-api.workload-tenant}") String tenant) {
    if (!directory.isAbsolute() || tenant.isBlank()) throw new IllegalArgumentException("ONB_API_CUSTODY_CONFIGURATION_INVALID");
    this.directory = directory.normalize();
    this.tenant = tenant;
  }

  @Override public String store(String tenant, String slot, UUID command, byte[] secret) {
    var target = target(tenant,slot);
    if (!validSecret(secret)) throw SourceApiConversation.invalid();
    var staging = directory.resolve(".ouf-source-write-" + command);
    boolean staged = false;
    try {
      checkDirectory();
      var permissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
      try (var file = FileChannel.open(staging, java.util.Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NO_LINK), permissions)) {
        staged = true;
        var input = ByteBuffer.wrap(secret);
        while (input.hasRemaining()) file.write(input);
        witness(staging).write(RECEIPT, StandardCharsets.US_ASCII.encode(command.toString()));
        file.force(true);
      }
      Files.move(staging,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
      syncDirectory();
      return readReceipt(tenant,slot,command);
    } catch (IOException | UnsupportedOperationException failed) {
      throw unconfirmed();
    } finally {
      if (staged) {
        try { Files.deleteIfExists(staging); }
        catch (IOException ignored) { /* The retained private staging file requires deposit reconciliation. */ }
      }
    }
  }

  @Override public String readReceipt(String tenant, String slot, UUID command) {
    return reconcile(tenant,slot,command).orElseThrow(SourceApiFileCustody::unconfirmed);
  }

  @Override public Optional<String> reconcile(String tenant, String slot, UUID command) {
    var file = target(tenant,slot);
    try {
      checkDirectory();
      if (!Files.notExists(directory.resolve(".ouf-source-write-" + command), NO_LINK)) throw unconfirmed();
      if (Files.notExists(file,NO_LINK)) {
        syncDirectory();
        return Optional.empty();
      }
      if (!Files.isRegularFile(file,NO_LINK) || !Long.valueOf(1).equals(((Number)Files.getAttribute(file,"unix:nlink",NO_LINK)).longValue()))
        throw unconfirmed();
      var attrs = witness(file);
      if (attrs.size(RECEIPT) != 36) throw unconfirmed();
      var proof = ByteBuffer.allocate(36);
      attrs.read(RECEIPT,proof);
      var stored = StandardCharsets.US_ASCII.decode(proof.flip()).toString();
      var storedCommand = UUID.fromString(stored);
      if (!stored.equals(storedCommand.toString())) throw unconfirmed();
      syncDirectory();
      return command.equals(storedCommand) ? Optional.of(slot) : Optional.empty();
    } catch (IOException | UnsupportedOperationException | IllegalArgumentException failed) {
      throw unconfirmed();
    }
  }

  static boolean validSecret(byte[] value) {
    if (value.length < 16 || value.length > 8192) return false;
    int data = 0;
    boolean padding = false;
    for (byte b : value) {
      if (b == '=') padding = true;
      else if (padding || !(b >= 'A' && b <= 'Z' || b >= 'a' && b <= 'z' || b >= '0' && b <= '9' || "._~+/-".indexOf(b) >= 0))
        return false;
      else data++;
    }
    return data >= 16 && data <= 4096;
  }

  private Path target(String tenant, String reference) {
    if (!this.tenant.equals(tenant) || reference == null || !reference.matches("secret://[a-z0-9][a-z0-9-]{0,62}"))
      throw SourceApiConversation.denied();
    return directory.resolve(reference.substring("secret://".length()));
  }

  private void checkDirectory() throws IOException {
    if (!Files.isDirectory(directory,NO_LINK)) throw unconfirmed();
    var permissions = Files.getPosixFilePermissions(directory,NO_LINK);
    if (permissions.contains(PosixFilePermission.GROUP_WRITE) || permissions.contains(PosixFilePermission.OTHERS_WRITE))
      throw unconfirmed();
  }

  private void syncDirectory() throws IOException {
    try (var parent = FileChannel.open(directory,StandardOpenOption.READ,NO_LINK)) { parent.force(true); }
  }

  private static UserDefinedFileAttributeView witness(Path file) {
    var view = Files.getFileAttributeView(file,UserDefinedFileAttributeView.class,NO_LINK);
    if (view == null) throw unconfirmed();
    return view;
  }

  private static RuntimeException unconfirmed() {
    return SourceApiConversation.unavailable("ONB_API_CUSTODY_RECONCILIATION_REQUIRED");
  }
}
