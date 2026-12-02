package it.comune.trieste.ouf.onboarding.application;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import it.comune.trieste.ouf.onboarding.application.OnboardingService.ActiveApiPublication;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/** Publishes a short-lived, private allowlist for the Gateway southbound adapter. */
@Component
@ConditionalOnProperty(prefix = SourceApiActivePublications.PREFIX, name = "enabled", havingValue = "true")
class SourceApiActivePublications {
  static final String PREFIX = "ouf.onboarding.source-api.active-publications";
  private static final String SCHEDULER = "sourceApiActivePublicationsScheduler";
  private static final String SCHEMA = "ouf.source-api-active-publications.v1";
  private static final String REGISTRY_SCHEMA = "ouf.source-api-binding-registry.v1";
  static final int MAX_ROWS = 4096;
  private static final int MAX_FILE_BYTES = 1_048_576;
  private static final int MAX_LEASE_SECONDS = 30;
  private static final LinkOption NO_LINK = LinkOption.NOFOLLOW_LINKS;
  private static final Set<PosixFilePermission> PRIVATE_PERMISSIONS = Set.copyOf(PosixFilePermissions.fromString("rw-------"));
  private static final Logger LOG = LoggerFactory.getLogger(SourceApiActivePublications.class);

  // Gateway source_api_adapter.py uses fullmatch for these identifiers.
  private static final Pattern TENANT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
  private static final Pattern BINDING_REF = Pattern.compile("gateway://sources/[a-z0-9][a-z0-9-]{0,62}");
  private static final Pattern COLLECTION = Pattern.compile("[a-z][a-z0-9_-]{0,62}");
  private static final Pattern OPAQUE = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
  private static final Comparator<ActiveApiPublication> ASSOCIATION = Comparator
      .comparing(ActiveApiPublication::tenant).thenComparing(ActiveApiPublication::bindingRef)
      .thenComparing(ActiveApiPublication::collection);

  private final OnboardingService onboarding;
  private final ObjectMapper json;
  private final ObjectReader documentReader;
  private final TransactionTemplate transaction;
  private final Clock clock;
  private final Path output;
  private final Path registry;
  private final String installation;
  private final int leaseSeconds;
  private Failure lastFailure;

  @Autowired
  SourceApiActivePublications(Environment env, OnboardingService onboarding, ObjectMapper json,
      PlatformTransactionManager transactions) {
    this(env, onboarding, json, transactions, Clock.systemUTC());
  }

  SourceApiActivePublications(Environment env, OnboardingService onboarding, ObjectMapper json,
      PlatformTransactionManager transactions, Clock clock) {
    output = absolutePath(env, "output-file");
    registry = absolutePath(env, "registry-file");
    if (output.equals(registry)) throw invalidSetting("output-file", "must differ from registry-file");
    installation = env.getProperty(PREFIX + ".installation", "");
    if (!installation.matches("[!-~]{1,512}"))
      throw invalidSetting("installation", "must match the adapter admission installation (1–512 printable ASCII characters without spaces)");
    int refresh = seconds(env, "refresh-seconds", 10);
    if (refresh < 1 || refresh > 20) throw invalidSetting("refresh-seconds", "must be between 1 and 20");
    leaseSeconds = seconds(env, "lease-seconds", 30);
    if (leaseSeconds <= refresh || leaseSeconds > MAX_LEASE_SECONDS)
      throw invalidSetting("lease-seconds", "must exceed refresh-seconds and be at most 30");
    this.onboarding = onboarding;
    this.json = json;
    this.clock = clock;
    transaction = new TransactionTemplate(transactions);
    transaction.setReadOnly(true);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transaction.setTimeout(5);
    documentReader = json.readerFor(JsonNode.class)
        .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  }

  @Bean(name = SCHEDULER, defaultCandidate = false)
  static ThreadPoolTaskScheduler projectionScheduler() {
    var scheduler = new ThreadPoolTaskScheduler();
    scheduler.setThreadNamePrefix("source-api-publications-");
    return scheduler;
  }

  // Each fixed-delay cycle can issue a fresh lease from current evidence. Log only state changes.
  @Scheduled(fixedDelayString = "${" + PREFIX + ".refresh-seconds:10}", timeUnit = TimeUnit.SECONDS,
      scheduler = SCHEDULER)
  void refresh() {
    try {
      if (Boolean.TRUE.equals(transaction.execute(this::refreshLocked))) {
        if (lastFailure != null) LOG.info("Source API active publications projection recovered");
        lastFailure = null;
      }
    } catch (RuntimeException failed) {
      recordFailure(Failure.DATABASE_UNAVAILABLE);
    }
  }

  private boolean refreshLocked(TransactionStatus status) {
    if (!onboarding.tryLockActiveApiPublications()) return false;

    Failure stage = Failure.REGISTRY_UNAVAILABLE;
    try {
      long revision = registryRevision();
      // Start the lease before taking the database snapshot so a slow cycle cannot renew old evidence.
      long issuedAt = clock.instant().getEpochSecond();
      long expiresAt = issuedAt + leaseSeconds;
      stage = Failure.DATABASE_UNAVAILABLE;
      var rows = new ArrayList<>(onboarding.activeApiPublications());
      stage = Failure.PUBLICATIONS_INVALID;
      validateAndSort(rows);
      byte[] bytes = json.writeValueAsBytes(new Projection(SCHEMA, installation, revision, issuedAt, expiresAt, rows));
      if (bytes.length > MAX_FILE_BYTES) throw new IOException("Projection exceeds adapter limit");
      stage = Failure.OUTPUT_UNAVAILABLE;
      inParent(output, (directory, target) -> {
        replace(directory, target, bytes, issuedAt, expiresAt);
        return null;
      });
      return true;
    } catch (IOException | RuntimeException failed) {
      status.setRollbackOnly();
      recordFailure(stage);
      return false;
    }
  }

  private void recordFailure(Failure stage) {
    if (lastFailure != stage) LOG.warn("Source API active publications projection failed ({})", stage);
    lastFailure = stage;
  }

  private long registryRevision() throws IOException {
    return inParent(registry, (directory, name) -> {
      if (!fileAttributes(directory, name).isRegularFile()) throw new IOException("Invalid binding registry file");
      try (var input = Channels.newInputStream(directory.newByteChannel(name, Set.of(StandardOpenOption.READ, NO_LINK)))) {
        byte[] bytes = input.readNBytes(MAX_FILE_BYTES + 1);
        if (bytes.length > MAX_FILE_BYTES) throw new IOException("Binding registry exceeds adapter limit");
        String utf8 = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        JsonNode document = documentReader.readValue(utf8);
        JsonNode revision = document.path("revision");
        if (!REGISTRY_SCHEMA.equals(document.path("schema").textValue()) || !revision.isIntegralNumber()
            || !revision.canConvertToLong() || revision.longValue() < 1)
          throw new IOException("Invalid binding registry schema or revision");
        return revision.longValue();
      }
    });
  }

  private static void validateAndSort(List<ActiveApiPublication> rows) throws IOException {
    if (rows.size() > MAX_ROWS) throw new IOException("Too many active API publications");
    for (var row : rows) {
      if (!matches(TENANT, row.tenant()) || !matches(BINDING_REF, row.bindingRef()) || !matches(COLLECTION, row.collection())
          || !matches(OPAQUE, row.sourceId()) || !matches(OPAQUE, row.publicationId()))
        throw new IOException("Invalid active API publication");
    }
    rows.sort(ASSOCIATION);
    for (int i = 1; i < rows.size(); i++) {
      if (ASSOCIATION.compare(rows.get(i - 1), rows.get(i)) == 0)
        throw new IOException("Ambiguous active API publication");
    }
  }

  private void replace(SecureDirectoryStream<Path> directory, Path target, byte[] bytes, long issuedAt, long expiresAt)
      throws IOException {
    try {
      if (!fileAttributes(directory, target).isRegularFile()) throw new IOException("Invalid projection target");
    } catch (NoSuchFileException missing) {
      // The first refresh creates the target.
    }
    var temporary = Path.of(".ouf-active-publications-" + UUID.randomUUID());
    var permissions = PosixFilePermissions.asFileAttribute(PRIVATE_PERMISSIONS);
    boolean staged = false;
    try (var parent = (FileChannel) directory.newByteChannel(Path.of("."), Set.of(StandardOpenOption.READ, NO_LINK))) {
      // Check directory sync support before changing the visible projection.
      parent.force(true);
      try (var file = (FileChannel) directory.newByteChannel(temporary,
          Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NO_LINK), permissions)) {
        staged = true;
        var attributes = directory.getFileAttributeView(temporary, PosixFileAttributeView.class, NO_LINK).readAttributes();
        if (!attributes.permissions().equals(PRIVATE_PERMISSIONS)) throw new IOException("Projection requires mode 0600");
        var buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) file.write(buffer);
        file.force(true);
      }
      if (hasNewerProjection(directory, target, issuedAt, clock.instant().getEpochSecond())) return;
      long renameTime = clock.instant().getEpochSecond();
      if (renameTime < issuedAt || renameTime >= expiresAt) throw new IOException("Projection lease no longer valid");
      directory.move(temporary, directory, target);
      staged = false;
      // If this sync fails, the visible snapshot is already complete. After a crash, any surviving
      // snapshot expires on its own within its original lease of at most 30 seconds.
      parent.force(true);
    } finally {
      if (staged) directory.deleteFile(temporary);
    }
  }

  private boolean hasNewerProjection(SecureDirectoryStream<Path> directory, Path target, long issuedAt, long now)
      throws IOException {
    JsonNode existing;
    try (var input = Channels.newInputStream(directory.newByteChannel(target, Set.of(StandardOpenOption.READ, NO_LINK)))) {
      byte[] bytes = input.readNBytes(MAX_FILE_BYTES + 1);
      if (bytes.length > MAX_FILE_BYTES) return false;
      String utf8 = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
      existing = documentReader.readValue(utf8);
    } catch (NoSuchFileException | JsonProcessingException | CharacterCodingException invalid) {
      return false;
    }

    if (existing == null || !existing.isObject() || existing.size() != 6
        || !SCHEMA.equals(existing.path("schema").textValue())
        || !installation.equals(existing.path("installation").textValue())) return false;
    JsonNode revision = existing.path("registryRevision");
    JsonNode issued = existing.path("issuedAt");
    JsonNode expires = existing.path("expiresAt");
    if (!revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue() < 1
        || !issued.isIntegralNumber() || !issued.canConvertToLong()
        || !expires.isIntegralNumber() || !expires.canConvertToLong()) return false;
    long existingIssuedAt = issued.longValue();
    long duration = expires.longValue() - existingIssuedAt;
    if (existingIssuedAt <= issuedAt || existingIssuedAt > now || expires.longValue() <= now
        || duration < 1 || duration > MAX_LEASE_SECONDS) return false;

    JsonNode publications = existing.path("publications");
    if (!publications.isArray() || publications.size() > MAX_ROWS) return false;
    var rows = new ArrayList<ActiveApiPublication>(publications.size());
    for (JsonNode row : publications) {
      if (!row.isObject() || row.size() != 5) return false;
      rows.add(new ActiveApiPublication(row.path("tenant").textValue(), row.path("bindingRef").textValue(),
          row.path("collection").textValue(), row.path("sourceId").textValue(), row.path("publicationId").textValue()));
    }
    try {
      validateAndSort(rows);
      return true;
    } catch (IOException invalid) {
      return false;
    }
  }

  private static BasicFileAttributes fileAttributes(SecureDirectoryStream<Path> directory, Path name)
      throws IOException {
    return directory.getFileAttributeView(name, BasicFileAttributeView.class, NO_LINK).readAttributes();
  }

  private static <T> T inParent(Path file, DirectoryOperation<T> operation) throws IOException {
    try (var root = Files.newDirectoryStream(file.getRoot())) {
      if (!(root instanceof SecureDirectoryStream<Path> directory))
        throw new IOException("Secure directory operations are required");
      return inParent(directory, file, 0, operation);
    }
  }

  private static <T> T inParent(SecureDirectoryStream<Path> directory, Path file, int part, DirectoryOperation<T> operation)
      throws IOException {
    if (part == file.getNameCount() - 1) return operation.apply(directory, file.getFileName());
    try (var child = directory.newDirectoryStream(file.getName(part), NO_LINK)) {
      return inParent(child, file, part + 1, operation);
    }
  }

  private static boolean matches(Pattern pattern, String value) {
    return value != null && pattern.matcher(value).matches();
  }

  private static Path absolutePath(Environment env, String name) {
    try {
      var path = Path.of(env.getProperty(PREFIX + "." + name, "")).normalize();
      if (path.isAbsolute() && path.getFileName() != null) return path;
    } catch (InvalidPathException invalid) {
      // Avoid retaining the supplied path in the startup exception.
    }
    throw invalidSetting(name, "must be an absolute file path");
  }

  private static int seconds(Environment env, String name, int fallback) {
    try {
      return Integer.parseInt(env.getProperty(PREFIX + "." + name, Integer.toString(fallback)));
    } catch (NumberFormatException invalid) {
      throw invalidSetting(name, "must be an integer number of seconds");
    }
  }

  private static IllegalArgumentException invalidSetting(String name, String requirement) {
    return new IllegalArgumentException(PREFIX + "." + name + " " + requirement);
  }

  private enum Failure { REGISTRY_UNAVAILABLE, DATABASE_UNAVAILABLE, PUBLICATIONS_INVALID, OUTPUT_UNAVAILABLE }

  @FunctionalInterface
  private interface DirectoryOperation<T> {
    T apply(SecureDirectoryStream<Path> directory, Path name) throws IOException;
  }

  private record Projection(String schema, String installation, long registryRevision, long issuedAt, long expiresAt,
                            List<ActiveApiPublication> publications) {}
}
