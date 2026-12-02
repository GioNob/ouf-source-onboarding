package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.SourceApiActivePublications.PREFIX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.onboarding.application.OnboardingService.ActiveApiPublication;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class SourceApiActivePublicationsTest {
  // Gateway source_api_adapter.py, e27c9cb. Keep the contract vectors independent of the projector.
  private static final Pattern TENANT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
  private static final Pattern BINDING_REF = Pattern.compile("gateway://sources/[a-z0-9][a-z0-9-]{0,62}");
  private static final Pattern COLLECTION = Pattern.compile("[a-z][a-z0-9_-]{0,62}");
  private static final Pattern OPAQUE = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
  private static final String REGISTRY = """
      {"schema":"ouf.source-api-binding-registry.v1","revision":42,"other":{"ignored":true}}
      """;
  private static final Instant NOW = Instant.ofEpochSecond(1_800_000_000L, 123_000_000);
  private static final String BINDING = "gateway://sources/fixture";
  private static final ActiveApiPublication VALID = new ActiveApiPublication("tenant", BINDING, "points", "source-1", "pub-1");

  @TempDir Path root;
  private final ObjectMapper json = new ObjectMapper();
  private final OnboardingService onboarding = mock(OnboardingService.class);
  private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
  private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

  SourceApiActivePublicationsTest() {
    when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    when(onboarding.tryLockActiveApiPublications()).thenReturn(true);
  }

  @Test
  void disabledByDefaultAndExplicitlyDoesNotAccessDatabaseOrFiles() {
    for (String enabled : List.of("", property("enabled", "false"))) {
      context().withPropertyValues(property("output-file", output().toString()), property("refresh-seconds", "invalid"))
          .withPropertyValues(enabled.isEmpty() ? new String[0] : new String[]{enabled}).run(ctx -> {
            assertThat(ctx).hasNotFailed().doesNotHaveBean(SourceApiActivePublications.class);
            assertThat(output()).doesNotExist();
          });
    }
    verifyNoInteractions(onboarding);
  }

  @ParameterizedTest
  @CsvSource({"output-file,''", "output-file,private-relative-path", "registry-file,''",
      "registry-file,private-relative-path", "installation,''", "installation,private invalid value",
      "refresh-seconds,0", "refresh-seconds,21", "refresh-seconds,private-duration", "lease-seconds,10",
      "lease-seconds,31", "lease-seconds,private-duration"})
  void enabledInvalidSettingsFailStartupWithAPropertyName(String key, String value) {
    enabledContext().withPropertyValues(property(key, value)).run(ctx -> {
      assertThat(ctx).hasFailed();
      assertThat(ctx.getStartupFailure()).hasStackTraceContaining(PREFIX + "." + key)
          .rootCause().hasMessageNotContaining("private-").hasMessageNotContaining("private invalid value");
    });
  }

  @Test
  void enabledCanUseDefaultIntervals() {
    enabledContext().run(ctx -> assertThat(ctx).hasSingleBean(SourceApiActivePublications.class));
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  void enablingTheComponentSchedulesRefresh() throws Exception {
    Files.writeString(registry(), REGISTRY);
    var queried = new CountDownLatch(1);
    when(onboarding.activeApiPublications()).thenAnswer(call -> {
      queried.countDown();
      return List.of(VALID);
    });
    enabledContext().withUserConfiguration(Scheduling.class).run(ctx -> {
      assertThat(queried.await(5, TimeUnit.SECONDS)).isTrue();
      var scheduler = ctx.getBean("sourceApiActivePublicationsScheduler", ThreadPoolTaskScheduler.class);
      // This work runs after the in-flight refresh on the projection's single scheduler thread.
      scheduler.submit(() -> {}).get(5, TimeUnit.SECONDS);
      assertThat(json.readTree(output().toFile()).path("publications")).hasSize(1);
    });
  }

  @EnableScheduling
  static class Scheduling {}

  @Test
  @EnabledOnOs(OS.LINUX)
  void replacesExactDocumentInAssociationOrderWithPrivatePermissions() throws Exception {
    Files.writeString(registry(), REGISTRY);
    Files.createFile(output(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-r--r--")));
    when(onboarding.activeApiPublications()).thenReturn(List.of(
        new ActiveApiPublication("tenant", BINDING, "z", "z", "z"),
        new ActiveApiPublication("tenant", "gateway://sources/alpha", "z", "a", "a"),
        VALID, new ActiveApiPublication("Tenant_A:1", BINDING, "points_1", ".source:1", "pub-4")));

    projection(clock).refresh();

    var actual = json.readTree(output().toFile());
    assertThat(actual).isEqualTo(json.readTree("""
        {"schema":"ouf.source-api-active-publications.v1","installation":"fixture-installation",
         "registryRevision":42,"issuedAt":1800000000,"expiresAt":1800000030,
         "publications":[
           {"tenant":"Tenant_A:1","bindingRef":"gateway://sources/fixture","collection":"points_1","sourceId":".source:1","publicationId":"pub-4"},
           {"tenant":"tenant","bindingRef":"gateway://sources/alpha","collection":"z","sourceId":"a","publicationId":"a"},
           {"tenant":"tenant","bindingRef":"gateway://sources/fixture","collection":"points","sourceId":"source-1","publicationId":"pub-1"},
           {"tenant":"tenant","bindingRef":"gateway://sources/fixture","collection":"z","sourceId":"z","publicationId":"z"}
         ]}
        """));
    for (var row : actual.path("publications")) {
      assertThat(TENANT.matcher(row.path("tenant").asText()).matches()).isTrue();
      assertThat(BINDING_REF.matcher(row.path("bindingRef").asText()).matches()).isTrue();
      assertThat(COLLECTION.matcher(row.path("collection").asText()).matches()).isTrue();
      assertThat(OPAQUE.matcher(row.path("sourceId").asText()).matches()).isTrue();
      assertThat(OPAQUE.matcher(row.path("publicationId").asText()).matches()).isTrue();
    }
    assertThat(Files.getPosixFilePermissions(output())).isEqualTo(PosixFilePermissions.fromString("rw-------"));
    assertThat(((Number) Files.getAttribute(output(), "unix:nlink")).intValue()).isOne();
    assertNoStagingFile();
  }

  @ParameterizedTest
  @ValueSource(strings = {"{}", "{\"schema\":\"wrong\",\"revision\":1}", "{\"schema\":\"ouf.source-api-binding-registry.v1\",\"revision\":0}",
      "{\"schema\":\"ouf.source-api-binding-registry.v1\",\"revision\":1.0}",
      "{\"schema\":\"ouf.source-api-binding-registry.v1\",\"revision\":\"1\"}",
      "{\"schema\":\"ouf.source-api-binding-registry.v1\",\"revision\":true}",
      "{\"schema\":\"ouf.source-api-binding-registry.v1\",\"revision\":9223372036854775808}",
      "{\"schema\":\"ouf.source-api-binding-registry.v1\",\"revision\":1,\"revision\":2}",
      "{\"schema\":\"ouf.source-api-binding-registry.v1\",\"revision\":1} {}"})
  @EnabledOnOs(OS.LINUX)
  void invalidRegistryLeavesPreviousOutputToExpire(String invalid) throws Exception {
    Files.writeString(registry(), invalid);
    Files.writeString(output(), "previous");
    projection(clock).refresh();
    verify(onboarding, never()).activeApiPublications();
    assertPrevious();
  }

  static Stream<Arguments> invalidRows() {
    return Stream.of(
        Arguments.of(List.of(new ActiveApiPublication("-tenant", BINDING, "points", "source", "pub"))),
        Arguments.of(List.of(new ActiveApiPublication("tenant", BINDING + "/", "points", "source", "pub"))),
        Arguments.of(List.of(new ActiveApiPublication("tenant", BINDING, "0points", "source", "pub"))),
        Arguments.of(List.of(new ActiveApiPublication("tenant", BINDING, "points", "source ", "pub"))),
        Arguments.of(List.of(new ActiveApiPublication("tenant", BINDING, "points", "source", "x".repeat(129)))),
        Arguments.of(List.of(new ActiveApiPublication("tenant", BINDING, null, "source", "pub"))),
        Arguments.of(List.of(VALID, new ActiveApiPublication("tenant", BINDING, "points", "other", "other"))));
  }

  @ParameterizedTest
  @MethodSource("invalidRows")
  @EnabledOnOs(OS.LINUX)
  void invalidFormatsAndAmbiguityLeavePreviousOutputToExpire(List<ActiveApiPublication> rows) throws Exception {
    Files.writeString(registry(), REGISTRY);
    Files.writeString(output(), "previous");
    when(onboarding.activeApiPublications()).thenReturn(rows);
    projection(clock).refresh();
    assertPrevious();
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  void refusesTooManyRowsAndOversizedDocuments() throws Exception {
    Files.writeString(registry(), REGISTRY);
    Files.writeString(output(), "previous");
    var tooMany = IntStream.rangeClosed(0, 4096)
        .mapToObj(i -> new ActiveApiPublication("tenant", BINDING, "p" + i, "source", "pub")).toList();
    var tooLarge = IntStream.range(0, 4096)
        .mapToObj(i -> new ActiveApiPublication("t".repeat(128), BINDING, "p" + i, "s".repeat(128), "p".repeat(128))).toList();
    when(onboarding.activeApiPublications()).thenReturn(tooMany).thenReturn(tooLarge);
    var projection = projection(clock);
    projection.refresh();
    assertPrevious();
    projection.refresh();
    assertPrevious();
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  void databaseFailureExpiresTheOldProjectionAndAHealthyCycleCanPublishAnEmptySnapshot() throws Exception {
    Files.writeString(registry(), REGISTRY);
    Files.writeString(output(), "previous");
    when(onboarding.activeApiPublications()).thenThrow(new DataAccessResourceFailureException("private detail"))
        .thenReturn(List.of());
    var projection = projection(clock);
    projection.refresh();
    assertPrevious();
    projection.refresh();
    assertThat(json.readTree(output().toFile()).path("publications")).isEmpty();
    assertNoStagingFile();
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  void removesStagingFileWhenLeaseExpiresBeforeRename() throws Exception {
    Files.writeString(registry(), REGISTRY);
    Files.writeString(output(), "previous");
    when(onboarding.activeApiPublications()).thenReturn(List.of(VALID));
    var stalledClock = mock(Clock.class);
    when(stalledClock.instant()).thenReturn(NOW, NOW.plusSeconds(30));
    projection(stalledClock).refresh();
    assertPrevious();
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  void rejectsRegistryAndOutputSymlinksIncludingParentDirectories() throws Exception {
    Path elsewhere = Files.createDirectory(root.resolve("elsewhere"));
    Files.writeString(elsewhere.resolve("registry.json"), REGISTRY);
    Files.writeString(elsewhere.resolve("active.json"), "previous");
    Path link = Files.createSymbolicLink(root.resolve("linked-dir"), elsewhere);
    Files.createSymbolicLink(registry(), elsewhere.resolve("registry.json"));
    projection(clock).refresh();
    Files.delete(registry());
    var linkedRegistry = settings().withProperty(PREFIX + ".registry-file", link.resolve("registry.json").toString());
    new SourceApiActivePublications(linkedRegistry, onboarding, json, transactions, clock).refresh();
    verify(onboarding, never()).activeApiPublications();

    Files.writeString(registry(), REGISTRY);
    when(onboarding.activeApiPublications()).thenReturn(List.of(VALID));
    Files.createSymbolicLink(output(), elsewhere.resolve("active.json"));
    projection(clock).refresh();
    assertThat(Files.isSymbolicLink(output())).isTrue();
    var linkedOutput = settings().withProperty(PREFIX + ".output-file", link.resolve("active.json").toString());
    new SourceApiActivePublications(linkedOutput, onboarding, json, transactions, clock).refresh();
    assertThat(elsewhere.resolve("active.json")).hasContent("previous");
    assertNoStagingFile();
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  void skipsAContendedCycleAndRenamesBeforeCommittingTheNextCycle() throws Exception {
    Files.writeString(registry(), REGISTRY);
    when(onboarding.tryLockActiveApiPublications()).thenReturn(false, true);
    when(onboarding.activeApiPublications()).thenReturn(List.of(VALID));
    var projection = projection(clock);

    projection.refresh();
    verify(onboarding, never()).activeApiPublications();
    assertThat(output()).doesNotExist();

    doAnswer(call -> {
      assertThat(json.readTree(output().toFile()).path("publications").path(0).path("publicationId").asText())
          .isEqualTo("pub-1");
      return null;
    }).when(transactions).commit(any());
    projection.refresh();
    verify(onboarding).activeApiPublications();
    assertThat(output()).isRegularFile();
    assertNoStagingFile();
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  void lateReplicaCannotRestoreAnOlderPublicationAfterLosingItsLock() throws Exception {
    Files.writeString(registry(), REGISTRY);
    var newer = new ActiveApiPublication("tenant", BINDING, "points", "source-1", "pub-2");
    var lockAvailable = new AtomicBoolean(true);
    when(onboarding.tryLockActiveApiPublications()).thenAnswer(call -> lockAvailable.getAndSet(false));
    when(onboarding.activeApiPublications()).thenReturn(List.of(VALID)).thenReturn(List.of(newer));
    var second = projection(Clock.fixed(NOW.plusSeconds(1), ZoneOffset.UTC));
    var firstClock = mock(Clock.class);
    when(firstClock.instant()).thenReturn(NOW).thenAnswer(call -> {
      // Simulate A's lock being lost after reading P1, allowing B to acquire it and publish P2.
      assertThat(lockAvailable.getAndSet(true)).isFalse();
      second.refresh();
      assertThat(json.readTree(output().toFile()).path("publications").path(0).path("publicationId").asText())
          .isEqualTo("pub-2");
      return NOW.plusSeconds(2);
    }).thenReturn(NOW.plusSeconds(2));

    projection(firstClock).refresh();

    var visible = json.readTree(output().toFile());
    assertThat(visible.path("issuedAt").longValue()).isEqualTo(NOW.plusSeconds(1).getEpochSecond());
    assertThat(visible.path("publications").path(0).path("publicationId").asText()).isEqualTo("pub-2");
    assertNoStagingFile();
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  void replacesNewerProjectionWithInvalidPublications() throws Exception {
    Files.writeString(registry(), REGISTRY);
    Files.writeString(output(), """
        {"schema":"ouf.source-api-active-publications.v1","installation":"fixture-installation",
         "registryRevision":42,"issuedAt":1800000001,"expiresAt":1800000031,"publications":[{}]}
        """);
    when(onboarding.activeApiPublications()).thenReturn(List.of(VALID));
    var firstClock = mock(Clock.class);
    when(firstClock.instant()).thenReturn(NOW, NOW.plusSeconds(2));

    projection(firstClock).refresh();

    var visible = json.readTree(output().toFile());
    assertThat(visible.path("issuedAt").longValue()).isEqualTo(NOW.getEpochSecond());
    assertThat(visible.path("publications").path(0).path("publicationId").asText()).isEqualTo("pub-1");
    assertNoStagingFile();
  }

  private ApplicationContextRunner context() {
    return new ApplicationContextRunner().withUserConfiguration(SourceApiActivePublications.class)
        .withBean(OnboardingService.class, () -> onboarding).withBean(ObjectMapper.class, () -> json)
        .withBean(PlatformTransactionManager.class, () -> transactions);
  }

  private ApplicationContextRunner enabledContext() {
    return context().withPropertyValues(property("enabled", "true"), property("output-file", output().toString()),
        property("registry-file", registry().toString()), property("installation", "fixture-installation"));
  }

  private static String property(String key, String value) {
    return PREFIX + "." + key + "=" + value;
  }

  private MockEnvironment settings() {
    return new MockEnvironment().withProperty(PREFIX + ".output-file", output().toString())
        .withProperty(PREFIX + ".registry-file", registry().toString()).withProperty(PREFIX + ".installation", "fixture-installation");
  }

  private SourceApiActivePublications projection(Clock time) {
    return new SourceApiActivePublications(settings(), onboarding, json, transactions, time);
  }

  private Path registry() { return root.resolve("registry.json"); }
  private Path output() { return root.resolve("active.json"); }

  private void assertPrevious() throws Exception {
    assertThat(output()).hasContent("previous");
    assertNoStagingFile();
  }

  private void assertNoStagingFile() throws Exception {
    try (var files = Files.list(root)) {
      assertThat(files.map(Path::getFileName).map(Path::toString).toList())
          .noneMatch(name -> name.startsWith(".ouf-active-publications-"));
    }
  }
}
