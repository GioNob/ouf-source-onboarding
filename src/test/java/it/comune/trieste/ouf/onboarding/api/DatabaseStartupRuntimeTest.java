package it.comune.trieste.ouf.onboarding.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.*;
import java.time.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;

/** Use a disposable PostgreSQL database with the usual OUF_ONB_DB_* settings. */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext
class DatabaseStartupRuntimeTest {
  @TestBean DataSource dataSource;
  @TestBean Clock startupClock;

  // Only the test thread advances past the retry deadline. Background ticks see the initial time.
  static class ManualClock extends Clock {
    final ThreadLocal<Instant> now = ThreadLocal.withInitial(() -> Instant.EPOCH);
    @Override public ZoneId getZone() { return ZoneOffset.UTC; }
    @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
    @Override public Instant instant() { return now.get(); }
  }

  static ManualClock startupClock() { return new ManualClock(); }

  static class PausedDatabase extends DriverManagerDataSource {
    volatile boolean online;
    PausedDatabase() {
      super(System.getenv("OUF_ONB_DB_URL"), System.getenv("OUF_ONB_DB_USER"), System.getenv("OUF_ONB_DB_PASSWORD"));
    }
    @Override public Connection getConnection() throws SQLException {
      if (!online) throw new SQLException("offline", "08001");
      return super.getConnection();
    }
  }

  static PausedDatabase dataSource() { return new PausedDatabase(); }

  @Test void resumesMigrationAndRegistrationWithoutRestart(@Autowired StartupAvailability startup,
      @Autowired MockMvc http, @Autowired JdbcClient db) throws Exception {
    http.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
    http.perform(get("/actuator/health/readiness")).andExpect(status().isServiceUnavailable());
    ((PausedDatabase) dataSource).online = true;
    ((ManualClock) startupClock).now.set(Instant.EPOCH.plusSeconds(6));
    try {
      startup.database.poll();
      http.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
      assertThat(db.sql("select count(*) from ouf_authorization.capability_registration")
          .query(Long.class).single()).isPositive();
      var time = (ManualClock) startupClock;
      ((PausedDatabase) dataSource).online = false;
      time.now.set(Instant.EPOCH.plusSeconds(16));
      startup.database.poll();
      http.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
      time.now.set(Instant.EPOCH.plusSeconds(22));
      startup.database.poll();
      http.perform(get("/actuator/health/readiness")).andExpect(status().isServiceUnavailable());
      http.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
      ((PausedDatabase) dataSource).online = true;
      time.now.set(Instant.EPOCH.plusSeconds(40));
      startup.database.poll();
      http.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
    } finally {
      ((ManualClock) startupClock).now.remove();
    }
  }
}
