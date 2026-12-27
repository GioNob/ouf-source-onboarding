package it.comune.trieste.ouf.onboarding.application;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.onboarding.domain.DomainFailure;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;

/** D-213. Run only on a fresh isolated PostgreSQL test database. */
class CertificateSettingsPostgresTest {
  private PrincipalContext actor(String name,String tenant) {
    return new PrincipalContext(name,tenant,PrincipalContext.ActorType.HUMAN,null,"fixture-authentication",
        "fixture-issuer","fixture-audience",Set.of(CertificateSettings.MANAGE));
  }

  @Test void firstWriterHistoryAndReplay() throws Exception {
    var source=new DriverManagerDataSource(Objects.requireNonNull(System.getenv("OUF_ONB_DB_URL")),
        System.getenv("OUF_ONB_DB_USER"),System.getenv("OUF_ONB_DB_PASSWORD"));
    Flyway.configure().dataSource(source).schemas("ouf_onboarding").defaultSchema("ouf_onboarding").load().migrate();
    var db=JdbcClient.create(source);
    var tx=new TransactionTemplate(new DataSourceTransactionManager(source));
    var json=new ObjectMapper();
    var service=new CertificateSettings(db,tx,json,CertificateSettingsTest.ROWS,"");
    String tenant=UUID.randomUUID().toString();
    var initial=service.download(tenant);
    assertThat(initial).isEqualTo(json.readTree("""
        {"schema":"ouf.certificate-settings.v1","author":"OUF","date":"1970-01-01T00:00:00Z","defaults":{},"rows":{}}
        """));
    var value=json.readTree("""
        {"defaults":{"hourUTC":1},"rows":{"gateway":{"advance":25}}}
        """);
    var bad=json.readTree("{\"defaults\":{\"hourUTC\":24},\"rows\":{}}");
    assertThatThrownBy(()->service.change(actor("a",tenant),UUID.randomUUID(),0,bad)).isInstanceOf(DomainFailure.class);
    assertThat(service.download(tenant)).isEqualTo(initial);
    var start=new CyclicBarrier(2);
    var keys=Map.of("a",UUID.randomUUID(),"b",UUID.randomUUID());
    try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var calls=keys.keySet().stream().map(name->pool.submit(()->{
        start.await(10,TimeUnit.SECONDS);
        try { service.change(actor(name,tenant),keys.get(name),0,value); return 204; }
        catch (DomainFailure conflict) { return conflict.status().value(); }
      })).toList();
      assertThat(List.of(calls.getFirst().get(),calls.getLast().get())).containsExactlyInAnyOrder(204,409);
    }
    var saved=service.download(tenant);
    String winner=saved.get("author").asText();
    assertThat(winner).isIn("a","b");
    assertThat(saved.get("rows")).isEqualTo(value.get("rows"));
    assertThat(service.download("other-"+tenant)).isEqualTo(initial);
    var reset=json.readTree("{\"defaults\":{},\"rows\":{}}");
    service.change(actor("c",tenant),UUID.randomUUID(),1,reset);
    service.change(actor(winner,tenant),keys.get(winner),0,value);
    var after=service.download(tenant);
    assertThat(after.get("defaults")).isEqualTo(reset.get("defaults"));
    assertThat(Instant.parse(after.get("date").asText())).isAfter(Instant.parse(saved.get("date").asText()));
    assertThat(service.page(tenant).get("changes")).isEqualTo(List.of(
        new CertificateSettings.Change(2,value,reset,"c",after.get("date").asText()),
        new CertificateSettings.Change(1,reset,value,winner,saved.get("date").asText())));
    assertThatThrownBy(()->db.sql("update ouf_onboarding.certificate_settings set version=10 where tenant_id=:t")
        .param("t",tenant).update()).isInstanceOf(org.springframework.dao.DataAccessException.class);
  }
}
