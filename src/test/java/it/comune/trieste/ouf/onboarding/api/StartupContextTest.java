package it.comune.trieste.ouf.onboarding.api;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.sql.SQLException;
import java.time.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
    "spring.task.scheduling.pool.size=3", "spring.task.scheduling.thread-name-prefix=probe-test-",
    "spring.task.scheduling.shutdown.await-termination=true",
    "ouf.iam.enabled=true", "ouf.iam.issuer=https://iam.invalid", "ouf.iam.audience=gateway",
    "ouf.authorization.ths.enabled=true", "ouf.authorization.ths.public-origin=https://ouf.invalid",
    "spring.security.oauth2.client.registration.ouf-ths.provider=ente",
    "spring.security.oauth2.client.registration.ouf-ths.client-id=ths",
    "spring.security.oauth2.client.registration.ouf-ths.client-secret=fixture",
    "spring.security.oauth2.client.registration.ouf-ths.authorization-grant-type=authorization_code",
    "spring.security.oauth2.client.registration.ouf-ths.redirect-uri={baseUrl}/login/oauth2/code/{registrationId}",
    "spring.security.oauth2.client.registration.ouf-ths.scope=openid",
    "spring.security.oauth2.client.provider.ente.issuer-uri=https://iam.invalid"
})
@AutoConfigureMockMvc
class StartupContextTest {
  @TestBean Clock startupClock;
  @TestBean DataSource dataSource;
  static Clock startupClock() { return Clock.fixed(Instant.EPOCH, ZoneOffset.UTC); }
  @TestBean org.springframework.security.oauth2.jwt.JwtDecoder jwtDecoder;

  static DataSource dataSource() throws SQLException {
    var db = mock(DataSource.class);
    when(db.getConnection()).thenThrow(new SQLException("offline", "08001"));
    return db;
  }

  static IamKeys jwtDecoder() {
    return new IamKeys("https://iam.invalid", "gateway", Clock.fixed(Instant.EPOCH, ZoneOffset.UTC),
        url -> { throw new StartupCheck.Waiting(); });
  }

  @Test void schedulerUsesBootSettings(@Autowired org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler scheduler) {
    org.assertj.core.api.Assertions.assertThat(scheduler.getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(3);
    org.assertj.core.api.Assertions.assertThat(scheduler.getThreadNamePrefix()).isEqualTo("probe-test-");
    org.assertj.core.api.Assertions.assertThat(scheduler).extracting("waitForTasksToCompleteOnShutdown").isEqualTo(true);
  }

  @Test void poolKeepsDefaults() throws Exception {
    var env = new org.springframework.boot.env.YamlPropertySourceLoader().load("production",
        new org.springframework.core.io.ClassPathResource("application.yml")).getFirst();
    org.assertj.core.api.Assertions.assertThat(env.getProperty("spring.datasource.hikari.minimum-idle")).isNull();
    org.assertj.core.api.Assertions.assertThat(env.getProperty("spring.datasource.hikari.connection-timeout")).isNull();
  }

  @Test void dependenciesDown(@Autowired MockMvc http) throws Exception {
    http.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
    http.perform(get("/actuator/health/readiness")).andExpect(status().isServiceUnavailable());
    http.perform(get("/actuator/health/functions")).andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.components.startup.details.IAM").value("WAITING"))
        .andExpect(jsonPath("$.components.startup.details.DATABASE").value("WAITING"))
        .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("iam.invalid"))));
    http.perform(get("/api/onboarding/v1/sources/test").header("Authorization","Bearer unverified"))
        .andExpect(status().isServiceUnavailable()).andExpect(header().string("X-OUF-Startup","waiting"));
    http.perform(get("/trusted-human/onboarding/")).andExpect(status().isServiceUnavailable())
        .andExpect(content().string(org.hamcrest.Matchers.containsString("In attesa")));
  }
}
