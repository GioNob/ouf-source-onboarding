package it.comune.trieste.ouf.onboarding.api;

import it.comune.trieste.ouf.onboarding.authorization.AuthorizationRuntimeSynchronizer;
import it.comune.trieste.ouf.onboarding.authorization.ReleaseCapabilityRegistration;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.Filter;
import jakarta.servlet.http.*;
import java.sql.*;
import java.time.*;
import java.util.concurrent.*;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.*;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.health.contributor.*;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.*;
import org.springframework.core.Ordered;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.security.oauth2.jwt.JwtDecoder;

@Configuration(value="startupHealthIndicator", proxyBeanMethods=false)
class StartupAvailability implements HealthIndicator, ApplicationRunner {
  private final ScheduledExecutorService observers = Executors.newScheduledThreadPool(2);
  final StartupCheck database;
  private final IamKeys iam;
  private boolean initialized;

  StartupAvailability(DataSource source, ObjectProvider<Flyway> migrations,
      AuthorizationRuntimeSynchronizer authorization, ReleaseCapabilityRegistration capabilities,
      ObjectProvider<JwtDecoder> decoder, Clock startupClock) {
    iam = decoder.getIfAvailable() instanceof IamKeys keys ? keys : null;
    database = new StartupCheck("DATABASE", startupClock, 10, () -> {
      try {
        try (var connection = source.getConnection()) {
          if (connection == null || !connection.isValid(2)) throw new StartupCheck.Waiting();
        }
        if (!initialized) {
          migrations.ifAvailable(Flyway::migrate);
          authorization.initialize();
          capabilities.run(null);
          initialized = true;
        }
      } catch (SQLException | RuntimeException failure) {
        if (failure instanceof StartupCheck.Waiting || temporary(failure)) throw new StartupCheck.Waiting(failure);
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
          if (cause instanceof SQLException) throw new StartupCheck.Invalid(failure);
        }
        throw new IllegalStateException("Onboarding database initialization failed", failure);
      }
    });
  }

  @Bean static Clock startupClock() { return Clock.systemUTC(); }

  // Move Boot's automatic migration into the same barrier as ACTIVE and the release catalogue.
  @Bean static FlywayMigrationStrategy deferredMigration() { return flyway -> {}; }

  static boolean temporary(Throwable failure) {
    boolean unavailable = false;
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql && sql.getSQLState() != null) {
        switch (sql.getSQLState()) {
          case "08001", "08003", "08006", "53300", "57P01", "57P02", "57P03": unavailable = true; break;
          default: return false;
        }
      }
      if (cause instanceof java.net.SocketException || cause instanceof java.net.SocketTimeoutException
          || cause instanceof java.net.UnknownHostException || cause instanceof SQLTransientConnectionException) unavailable = true;
    }
    return unavailable;
  }

  @Override public void run(ApplicationArguments arguments) {
    if (iam != null) iam.check.poll();
    database.poll();
    if (iam != null) watch(iam.check);
    watch(database);
  }

  private void watch(StartupCheck check) {
    observers.scheduleWithFixedDelay(check::poll, 1, 1, TimeUnit.SECONDS);
  }

  @PreDestroy void stop() { observers.shutdownNow(); }

  private boolean iamReady() { return iam == null || iam.ready(); }

  @Override public Health health() {
    var db = database.result();
    boolean databaseReady = db.started() && db.failures() < 2;
    boolean iamReady = iamReady();
    var health = databaseReady && iamReady ? Health.up() : Health.outOfService();
    if (db.state() != StartupCheck.State.READY) health.withDetail("DATABASE", db.state().name());
    if (iam != null && (!iamReady || iam.check.state() != StartupCheck.State.READY))
      health.withDetail(iam.function(), iam.check.state() == StartupCheck.State.INVALID ? "INVALID" : "WAITING");
    return health.build();
  }

  @Bean FilterRegistrationBean<Filter> startupBarrier() {
    Filter filter = (request, response, chain) -> {
      var r = (HttpServletRequest) request;
      var db = database.result();
      var path = r.getRequestURI().substring(r.getContextPath().length());
      if (path.equals("/actuator/health") || path.startsWith("/actuator/health/")
          || db.started() && iamReady()) {
        chain.doFilter(request, response);
      } else {
        var s = (HttpServletResponse) response;
        boolean invalid=db.state()==StartupCheck.State.INVALID || iam!=null && !iamReady() && iam.check.state()==StartupCheck.State.INVALID;
        s.setHeader("X-OUF-Startup",invalid?"invalid":"waiting");
        if(!invalid) s.setHeader("Retry-After","5");
        ThsErrors.respond(r, s, 503);
      }
    };
    var registration = new FilterRegistrationBean<>(filter);
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
    return registration;
  }

  // All module workers use fixed delay. Keep their cadence, without touching an unmigrated database.
  // Two threads at least: a slow worker must not hold back the others.
  @Bean ThreadPoolTaskScheduler taskScheduler(org.springframework.boot.task.ThreadPoolTaskSchedulerBuilder builder,
      @org.springframework.beans.factory.annotation.Value("${spring.task.scheduling.pool.size:2}") int threads) {
    return builder.poolSize(Math.max(2, threads)).configure(new ThreadPoolTaskScheduler() {
      // A turn met before the database is ready is only postponed, never lost until the next period.
      private ScheduledFuture<?> cadence(Runnable task, Instant start, Duration delay) {
        var ran = new java.util.concurrent.atomic.AtomicBoolean();
        var retry = delay.compareTo(Duration.ofSeconds(1)) < 0 ? delay : Duration.ofSeconds(1);
        return super.schedule(() -> {
          ran.set(database.result().started());
          if (ran.get()) task.run();
        }, turn -> turn.lastCompletion() == null ? start : turn.lastCompletion().plus(ran.get() ? delay : retry));
      }
      @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant start, Duration delay) {
        return cadence(task, start, delay);
      }
      @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Duration delay) {
        return cadence(task, getClock().instant(), delay);
      }
    });
  }
}
