package it.comune.trieste.ouf.onboarding.application;

import static it.comune.trieste.ouf.onboarding.application.DatabaseFailure.*;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.*;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.net.*;
import java.sql.*;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.postgresql.util.*;
import org.springframework.dao.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.support.SQLExceptionSubclassTranslator;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.support.TransactionTemplate;

class DatabaseFailureTest {
  private static RuntimeException translated(SQLException failure) {
    return new SQLExceptionSubclassTranslator().translate("fixture", "select 1", failure);
  }

  private static RuntimeException cancelled(String reason) {
    var error = new PSQLException(new ServerErrorMessage(
        "SERROR\0C57014\0M" + reason + "\0Dstatement timeout\0\0"));
    var spring = translated(error);
    assertThat(spring).isInstanceOf(QueryTimeoutException.class).hasCause(error);
    return spring;
  }

  // Only the source of physical connections is fake. Hikari copies the SQLSTATE
  // and links the same driver exception through both cause and nextException.
  private static RuntimeException pool(PSQLException driver) throws SQLException {
    var source = mock(DataSource.class);
    when(source.getLoginTimeout()).thenReturn(2);
    when(source.getConnection()).thenThrow(driver);
    var config = new HikariConfig();
    config.setDataSource(source);
    config.setMaximumPoolSize(1);
    config.setMinimumIdle(0);
    config.setInitializationFailTimeout(-1);
    config.setConnectionTimeout(1000);
    try (var ds = new HikariDataSource(config)) {
      var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
      var failure = catchThrowableOfType(CannotCreateTransactionException.class,
          () -> tx.executeWithoutResult(status -> fail("unexpected connection")));
      assertThat(failure).hasCauseInstanceOf(SQLTransientConnectionException.class);
      var timeout = (SQLException) failure.getCause();
      assertThat(timeout.getSQLState()).isEqualTo(driver.getSQLState());
      assertThat(timeout.getCause()).isSameAs(driver);
      assertThat((Throwable) timeout.getNextException()).isSameAs(driver);
      return failure;
    }
  }

  static Stream<Arguments> outages() throws SQLException {
    var read = translated(new PSQLException("read", PSQLState.CONNECTION_FAILURE, new SocketTimeoutException()));
    assertThat(read).isInstanceOf(DataAccessResourceFailureException.class);
    return Stream.of(
        arguments("57014", cancelled("canceling statement due to statement timeout")),
        arguments("08001", pool(new PSQLException("connect", PSQLState.CONNECTION_UNABLE_TO_CONNECT,
            new SocketTimeoutException()))),
        arguments("08006", read),
        arguments("08006 EOF", translated(new PSQLException("read", PSQLState.CONNECTION_FAILURE,
            new java.io.EOFException()))),
        arguments("connect timeout", pool(new PSQLException(GT.tr("Connection attempt timed out."),
            PSQLState.CONNECTION_UNABLE_TO_CONNECT))),
        arguments("closed", translated(new PSQLException(GT.tr("This connection has been closed."),
            PSQLState.CONNECTION_DOES_NOT_EXIST))),
        arguments("closed stream", translated(new PSQLException(GT.tr("PGStream is closed"),
            PSQLState.CONNECTION_DOES_NOT_EXIST))),
        arguments("transaction", new TransactionTimedOutException("deadline")),
        arguments("nested transaction", new RuntimeException(new TransactionTimedOutException("deadline"))),
        arguments("transaction with SQL cause", new TransactionTimedOutException("deadline", new SQLException())),
        arguments("pool", new CannotCreateTransactionException("tx",
            new org.springframework.jdbc.CannotGetJdbcConnectionException("acquire",
                new SQLTransientConnectionException()))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("outages")
  void translatedOutagesResume(String state, RuntimeException failure) {
    assertThat(DatabaseFailure.classify(failure)).isEqualTo(TEMPORARY);
    assertThat(RowCsvPractice.retryDelay(failure)).isEqualTo(Duration.ZERO);
  }

  @ParameterizedTest
  @ValueSource(strings = {"53000","53100","53200","53300",
      "53400","57P01","57P02","57P03","40001","40P01","55P03","HYT00","HYT01"})
  void arbitraryWrappersAndNextDoNotHideAnOutage(String state) {
    var batch = new BatchUpdateException();
    batch.setNextException(new SQLException("fixture", state));
    assertThat(DatabaseFailure.classify(new RuntimeException(new Exception(batch)))).isEqualTo(TEMPORARY);
  }

  @ParameterizedTest
  @ValueSource(strings = {"08000","08001","08003","08004","08006","08007","08S01"})
  void connectionStateAloneIsNotEvidence(String state) {
    var batch = new BatchUpdateException();
    batch.setNextException(new SQLTransientConnectionException("fixture", state));
    assertThat(DatabaseFailure.classify(batch)).isEqualTo(PERMANENT);
    assertThat(DatabaseFailure.classify(new SQLException("fixture", state))).isEqualTo(PERMANENT);
  }

  static Stream<Arguments> permanentConnections() {
    // pgJDBC 42.7.12: MakeSSL, SslMode and ConnectionFactoryImpl.
    return Stream.of(
        arguments("TLS", new PSQLException(GT.tr("The hostname {0} could not be verified by hostnameverifier {1}.",
            "db.invalid", "PgjdbcHostnameVerifier"), PSQLState.CONNECTION_FAILURE)),
        arguments("sslmode", new PSQLException(GT.tr("Invalid sslmode value: {0}", "invalid"),
            PSQLState.CONNECTION_UNABLE_TO_CONNECT)),
        arguments("empty SCRAM", new PSQLException(GT.tr(
            "The server requested SCRAM-based authentication, but the password is an empty string."),
            PSQLState.CONNECTION_REJECTED)),
        arguments("missing SCRAM", new PSQLException(GT.tr(
            "The server requested SCRAM-based authentication, but no password was provided."),
            PSQLState.CONNECTION_REJECTED)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("permanentConnections")
  void permanentDriverDiagnosisSurvivesPoolAndTransactionTimeout(String label, PSQLException driver) throws Exception {
    var failure = pool(driver);
    assertThat(DatabaseFailure.classify(failure)).isEqualTo(PERMANENT);
    assertThat(RowCsvPractice.retryDelay(failure)).isNull();
    assertThat(DatabaseFailure.classify(new TransactionTimedOutException("deadline", failure))).isEqualTo(PERMANENT);
  }

  @Test void eofRequiresDriverTransportEvidenceAndDoesNotOverridePermanentDiagnosis() {
    var eof = new java.io.EOFException();
    assertThat(DatabaseFailure.classify(eof)).isEqualTo(NONE);
    assertThat(DatabaseFailure.classify(new SQLException("read", "08006", eof))).isEqualTo(PERMANENT);
    assertThat(DatabaseFailure.classify(new PSQLException("read", PSQLState.DATA_ERROR, eof))).isEqualTo(PERMANENT);
    var read = new PSQLException("read", PSQLState.CONNECTION_FAILURE, eof);
    read.setNextException(new SQLException("denied", "42501"));
    assertThat(DatabaseFailure.classify(translated(read))).isEqualTo(PERMANENT);
  }

  @Test void onlyTheDriverCanDiagnoseACauselessTransportFailure() {
    var timeout = GT.tr("Connection attempt timed out.");
    assertThat(DatabaseFailure.classify(new SQLException(timeout, "08001"))).isEqualTo(PERMANENT);
    assertThat(DatabaseFailure.classify(new PSQLException(timeout, PSQLState.CONNECTION_FAILURE))).isEqualTo(PERMANENT);
    assertThat(DatabaseFailure.classify(new PSQLException(
        new ServerErrorMessage("SFATAL\0C08001\0M" + timeout + "\0\0")))).isEqualTo(PERMANENT);
  }

  @Test void driverConnectionDiagnosticsMatchOriginalAndLocalizedMessages() {
    java.util.Map.of(
        "This connection has been closed.", PSQLState.CONNECTION_DOES_NOT_EXIST,
        "Connection has been closed.", PSQLState.CONNECTION_DOES_NOT_EXIST,
        "PGStream is closed", PSQLState.CONNECTION_DOES_NOT_EXIST,
        "Connection attempt timed out.", PSQLState.CONNECTION_UNABLE_TO_CONNECT
    ).forEach((message, state) -> {
      for (String diagnostic : java.util.List.of(message, GT.tr(message))) {
        assertThat(DatabaseFailure.classify(new PSQLException(diagnostic, state))).as(message).isEqualTo(TEMPORARY);
        assertThat(DatabaseFailure.classify(new PSQLException(diagnostic + " extra", state))).isEqualTo(PERMANENT);
      }
    });
  }

  @ParameterizedTest
  @ValueSource(strings = {"22001","23505","28P01","3D000","3F000","42P01","42501","0A000","XX001","F0000","08P01"})
  void permanentFactsWinOnEitherBranch(String state) {
    var denied = new SQLException("fixture", state);
    assertThat(DatabaseFailure.classify(new TransactionTimedOutException("deadline", denied))).isEqualTo(PERMANENT);
    var outage = new SQLException("fixture", "08006", new SocketTimeoutException());
    outage.setNextException(denied);
    assertThat(DatabaseFailure.classify(outage)).isEqualTo(PERMANENT);
    var batch = new SQLException("fixture", "53300", denied);
    batch.setNextException(new SQLTimeoutException());
    assertThat(DatabaseFailure.classify(batch)).isEqualTo(PERMANENT);
  }

  @Test void noRetryOnCancellationUnknownReasonOrPoolAuthenticationFailure() throws Exception {
    assertThat(DatabaseFailure.classify(cancelled("canceling statement due to user request"))).isEqualTo(PERMANENT);
    assertThat(DatabaseFailure.classify(cancelled("unproven"))).isEqualTo(PERMANENT);
    assertThat(DatabaseFailure.classify(pool(new PSQLException(
        new ServerErrorMessage("SFATAL\0C28P01\0Mdenied\0\0"))))).isEqualTo(PERMANENT);
  }

  @Test void copiedCancellationStateDoesNotHideTheServerDiagnostic() throws Exception {
    var timeout = new PSQLException(new ServerErrorMessage(
        "SERROR\0C57014\0Mcanceling statement due to statement timeout\0\0"));
    assertThat(DatabaseFailure.classify(pool(timeout))).isEqualTo(TEMPORARY);
    assertThat(DatabaseFailure.classify(translated(
        new PSQLException("statement timeout", PSQLState.QUERY_CANCELED)))).isEqualTo(TEMPORARY);
  }

  @Test void onlyProvenOutagesResume() {
    for (var fact : java.util.List.of(new SocketTimeoutException(), new ConnectException(),
        new SocketException("Connection reset"), new SQLTimeoutException()))
      assertThat(DatabaseFailure.classify(new RuntimeException(fact))).as(fact.getClass().getName()).isEqualTo(TEMPORARY);
    for (var fact : java.util.List.of(new CancellationException(), new InterruptedException(),
        new javax.net.ssl.SSLHandshakeException("invalid TLS"), new java.security.cert.CertificateException(),
        new java.security.DigestException(), new IllegalArgumentException(), new SQLInvalidAuthorizationSpecException()))
      assertThat(DatabaseFailure.classify(new SQLException("fixture", "08001", fact)))
          .as(fact.getClass().getName()).isEqualTo(PERMANENT);
    assertThat(DatabaseFailure.classify(new SQLException("fixture", "ZZ999"))).isEqualTo(PERMANENT);
    assertThat(DatabaseFailure.classify(new SQLTransientException())).isEqualTo(PERMANENT);
    assertThat(DatabaseFailure.classify(new SocketException("unknown"))).isEqualTo(NONE);
  }

  @Test void malformedGraphsDoNotAuthorizeRetries() {
    var cycle = new SQLException("fixture", "08006");
    cycle.setNextException(new SQLException(cycle));
    assertThat(DatabaseFailure.classify(cycle)).isEqualTo(PERMANENT);
    var deep = new SQLException("fixture", "08006");
    for (int i = 0; i < 64; i++) deep.setNextException(new SQLException());
    assertThat(DatabaseFailure.classify(deep)).isEqualTo(PERMANENT);
  }
}
