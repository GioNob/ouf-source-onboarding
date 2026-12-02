package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.SourceApiActivePublications.PREFIX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@EnabledOnOs(OS.LINUX)
@Transactional
class SourceApiActivePublicationsPostgresTest {
  private static final String TENANT = "projection-test";
  private static final String BINDING = "gateway://sources/projection-test";
  private static final Instant NOW = Instant.ofEpochSecond(1_800_000_000L);

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry props) {
    props.add("spring.datasource.url", () -> System.getenv("OUF_ONB_DB_URL"));
    props.add("spring.datasource.username", () -> System.getenv("OUF_ONB_DB_USER"));
    props.add("spring.datasource.password", () -> System.getenv("OUF_ONB_DB_PASSWORD"));
  }

  @Autowired JdbcClient db;
  @Autowired OnboardingService onboarding;
  @Autowired ObjectMapper json;
  @Autowired PlatformTransactionManager transactions;

  @Test
  void projectsOnlyTheActivePublicationForTheRegisteredApiCollection(@TempDir Path directory) throws Exception {
    String source = "projection-api-" + UUID.randomUUID();
    insertSource(source, "EXTERNAL_API");
    registerCollection(source, "points");
    UUID historical = publish(source, 1, false);
    UUID active = publish(source, 2, true);

    String draft = "projection-unpublished-" + UUID.randomUUID();
    insertSource(draft, "EXTERNAL_API");
    registerCollection(draft, "other");
    publish(draft, 1, false);

    String file = "projection-file-" + UUID.randomUUID();
    insertSource(file, "EXTERNAL_FILE");
    registerCollection(file, "file_points");
    publish(file, 1, true);

    String disabled = "projection-disabled-" + UUID.randomUUID();
    insertSource(disabled, "EXTERNAL_API");
    registerCollection(disabled, "disabled");
    publish(disabled, 1, true);
    db.sql("update ouf_onboarding.source set status = 'DISABLED' where source_id = :disabled")
        .param("disabled", disabled).update();

    Path output = directory.resolve("active.json");
    var projection = projection(output, Clock.fixed(NOW, ZoneOffset.UTC));

    projection.refresh();

    var publications = json.readTree(output.toFile()).path("publications");
    var expected = json.createObjectNode().put("tenant", TENANT).put("bindingRef", BINDING)
        .put("collection", "points").put("sourceId", source).put("publicationId", active.toString());
    assertThat(publications).anySatisfy(row -> assertThat(row).isEqualTo(expected));
    assertThat(publications).noneMatch(row -> row.path("publicationId").asText().equals(historical.toString())
        || row.path("sourceId").asText().equals(draft) || row.path("sourceId").asText().equals(file)
        || row.path("sourceId").asText().equals(disabled));

    db.sql("update ouf_onboarding.published_configuration set active = false where publication_id = :active")
        .param("active", active).update();
    projection.refresh();
    assertThat(json.readTree(output.toFile()).path("publications"))
        .noneMatch(row -> row.path("sourceId").asText().equals(source));
  }

  @Test
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  void concurrentConnectionCannotAcquireProjectionLockBeforeRename(@TempDir Path directory) throws Exception {
    Path output = directory.resolve("active.json");
    var clock = mock(Clock.class);
    var contender = new TransactionTemplate(transactions);
    contender.setReadOnly(true);
    contender.setTimeout(5);

    try (var pool = Executors.newSingleThreadExecutor()) {
      when(clock.instant()).thenReturn(NOW).thenAnswer(call -> {
        assertThat(output).doesNotExist();
        assertThat(db.sql("show transaction_read_only").query(String.class).single()).isEqualTo("on");
        assertThat(pool.submit(() -> contender.execute(status -> onboarding.tryLockActiveApiPublications()))
            .get(5, TimeUnit.SECONDS)).isFalse();
        return NOW;
      }).thenReturn(NOW);

      projection(output, clock).refresh();

      assertThat(output).isRegularFile();
      Boolean acquired = contender.execute(status -> onboarding.tryLockActiveApiPublications());
      assertThat(acquired).isTrue();
    }
  }

  private SourceApiActivePublications projection(Path output, Clock clock) throws Exception {
    Path registry = output.resolveSibling("registry.json");
    Files.writeString(registry, """
        {"schema":"ouf.source-api-binding-registry.v1","revision":2}
        """);
    var config = new MockEnvironment().withProperty(PREFIX + ".output-file", output.toString())
        .withProperty(PREFIX + ".registry-file", registry.toString())
        .withProperty(PREFIX + ".installation", "fixture-installation");
    return new SourceApiActivePublications(config, onboarding, json, transactions, clock);
  }

  private void insertSource(String source, String kind) {
    db.sql("""
        insert into ouf_onboarding.source (source_id, name, source_kind, acquisition_mode, owner_ref)
        values (:source, 'Projection fixture', :kind, 'PULL', 'fixture-owner')
        """).param("source", source).param("kind", kind).update();
  }

  private void registerCollection(String source, String collection) {
    UUID profile = UUID.randomUUID();
    db.sql("""
        insert into ouf_onboarding.api_unit_snapshot
          (profile_id, tenant_id, binding_ref, collection, source_id, profile_version, prepared_by, schema_version,
           fields_sha256, source_schema, unit_profile, schema_hash, extraction, readiness, status)
        values (:profile, :tenant, :binding, :collection, :source, 1, 'fixture-owner', '1',
                repeat('a', 64), '{}', '{}', 'sha256:' || repeat('a', 64), '{}', '{}', 'READY')
        """).param("profile", profile).param("tenant", TENANT).param("binding", BINDING)
        .param("collection", collection).param("source", source).update();
    db.sql("""
        insert into ouf_onboarding.api_unit_registration
          (tenant_id, binding_ref, collection, source_id, registered_by, first_profile_id)
        values (:tenant, :binding, :collection, :source, 'fixture-owner', :profile)
        """).param("tenant", TENANT).param("binding", BINDING).param("collection", collection)
        .param("source", source).param("profile", profile).update();
  }

  private UUID publish(String source, int version, boolean active) {
    UUID onboardingVersion = UUID.randomUUID();
    UUID publication = UUID.randomUUID();
    db.sql("""
        insert into ouf_onboarding.onboarding_version
          (onboarding_version_id, source_id, version, state, configuration_hash, frozen_at)
        values (:id, :source, :version, :state, 'sha256:' || repeat('a', 64), now())
        """).param("id", onboardingVersion).param("source", source).param("version", version)
        .param("state", active ? "ACTIVE" : "SUPERSEDED").update();
    db.sql("""
        insert into ouf_onboarding.published_configuration
          (publication_id, source_id, onboarding_version_id, bundle_version, bundle, checksum, active, effective_from)
        values (:publication, :source, :id, :version, '{}', 'sha256:' || repeat('a', 64), :active, now())
        """).param("publication", publication).param("source", source).param("id", onboardingVersion)
        .param("version", version).param("active", active).update();
    return publication;
  }
}
