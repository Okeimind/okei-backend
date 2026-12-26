package io.github.okeimind.api.error;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.okeimind.privacy.KeystoreAccessException;
import io.github.okeimind.shared.ErrorResponse;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.Objects;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * Quais falhas do banco respondem 503 com {@code Retry-After}, e o que a resposta e o log trazem.
 */
class DatabaseUnavailableTest {

  private static final String ADDRESS = "db.example.test:5432";

  private final ApiExceptionHandler handler = new ApiExceptionHandler();

  static Stream<Exception> unanswered() {
    return Stream.of(
        new CannotCreateTransactionException(
            "x", new SQLTransientConnectionException("timed out " + ADDRESS)),
        // A espera vencida do pool leva o estado da última tentativa de abrir conexão.
        new CannotCreateTransactionException(
            "x", new SQLTransientConnectionException("timed out " + ADDRESS, "53300")),
        new DataAccessResourceFailureException("x", new SQLException(ADDRESS, "08006")),
        new DataAccessResourceFailureException("x", new SQLException(ADDRESS, "08001")),
        new DataAccessResourceFailureException("x", new SQLException(ADDRESS, "57P01")),
        new DataAccessResourceFailureException("x", new SQLException("Connection is closed")),
        new KeystoreAccessException("read", "55P03"),
        new KeystoreAccessException("read", "08006"),
        new KeystoreAccessException("read", KeystoreAccessException.UNKNOWN));
  }

  @ParameterizedTest
  @MethodSource("unanswered")
  void databaseThatDoesNotAnswerIsA503(Exception failure) {
    ListAppender<ILoggingEvent> log = new ListAppender<>();
    log.start();
    Logger logger = (Logger) LoggerFactory.getLogger(DatabaseUnavailable.class);
    logger.addAppender(log);
    try {
      ResponseEntity<ErrorResponse> response =
          handler.handleUnexpected(failure, new MockHttpServletRequest());

      assertThat(response.getStatusCode().value()).isEqualTo(503);
      assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("1");
      assertThat(code(response)).isEqualTo("service_unavailable");
      assertThat(log.list)
          .singleElement()
          .satisfies(event -> {
            assertThat(event.getFormattedMessage())
                .isEqualTo("Database unavailable: " + failure.getClass().getName());
            assertThat(event.getThrowableProxy()).isNull();
          });
    } finally {
      logger.detachAppender(log);
    }
  }

  static Stream<Arguments> answered() {
    return Stream.of(
        Arguments.of(new DataAccessResourceFailureException("x", new SQLException("x", "23505"))),
        Arguments.of(new DataAccessResourceFailureException("x", new SQLException("x", "57014"))),
        Arguments.of(new KeystoreAccessException("read", "23505")),
        Arguments.of(new IllegalStateException("x")));
  }

  /** O servidor respondeu, ou a falha não é do banco: repetir não resolve. */
  @ParameterizedTest
  @MethodSource("answered")
  void otherFailuresStayA500(Exception failure) {
    ResponseEntity<ErrorResponse> response =
        handler.handleUnexpected(failure, new MockHttpServletRequest());

    assertThat(response.getStatusCode().value()).isEqualTo(500);
    assertThat(response.getHeaders().containsHeader("Retry-After")).isFalse();
    assertThat(code(response)).isEqualTo("internal_error");
  }

  @Test
  void failureWithoutACauseIsNotADatabaseFailure() {
    assertThat(DatabaseUnavailable.causes(new RuntimeException("x"))).isFalse();
  }

  private static String code(ResponseEntity<ErrorResponse> response) {
    return Objects.requireNonNull(response.getBody()).error().code();
  }
}
