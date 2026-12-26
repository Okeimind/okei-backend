package io.github.okeimind.api.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.shared.TableAccessException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A conexão que cai no meio de uma transação, com o pool e o gerenciador de transações de verdade:
 * qual exceção chega a quem responde.
 */
class ConnectionLostInTransactionTest {

  private static final SQLException ROLLBACK_FAILURE = new SQLException("x", "08006");

  /**
   * O repositório entrega só o estado, sem a causa. O pool fecha a conexão perdida, o rollback
   * falha nela, e a exceção do rollback toma o lugar da do repositório.
   */
  @ParameterizedTest
  @ValueSource(strings = {"08003", "08006", "57P01", "57P02", "57P03"})
  void connectionThatThePoolClosesIsUnavailable(String sqlState) {
    Throwable failure = failureOfATransactionThatLosesTheConnection(sqlState);

    assertThat(failure)
        .isInstanceOfSatisfying(
            TransactionSystemException.class,
            rollback ->
                assertThat(rollback.getApplicationException())
                    .isInstanceOf(TableAccessException.class));
    assertThat(DatabaseUnavailable.causes(failure)).isTrue();
  }

  /** Nestes estados o pool não fecha a conexão, mas o servidor já fechou, e o rollback falha. */
  @ParameterizedTest
  @ValueSource(strings = {"57P04", "57P05"})
  void connectionThatOnlyTheServerClosesIsUnavailable(String sqlState) {
    Throwable failure = failureOfATransactionThatLosesTheConnection(sqlState);

    assertThat(failure).isNotInstanceOf(TableAccessException.class).hasCause(ROLLBACK_FAILURE);
    assertThat(DatabaseUnavailable.causes(failure)).isTrue();
  }

  private static Throwable failureOfATransactionThatLosesTheConnection(String sqlState) {
    HikariConfig config = new HikariConfig();
    config.setDataSource(losingEveryStatement(sqlState));
    config.setMaximumPoolSize(1);
    try (HikariDataSource pool = new HikariDataSource(config)) {
      JdbcTemplate jdbc = new JdbcTemplate(pool);
      return catchThrowable(() ->
          new TransactionTemplate(new JdbcTransactionManager(pool))
              .executeWithoutResult(status -> {
                try {
                  jdbc.update("DELETE FROM t WHERE id = ?", 1);
                } catch (DataAccessException e) {
                  throw new TableAccessException("t", "delete", sqlState);
                }
              }));
    }
  }

  private static DataSource losingEveryStatement(String sqlState) {
    ClassLoader loader = ConnectionLostInTransactionTest.class.getClassLoader();
    Connection connection =
        (Connection)
            Proxy.newProxyInstance(
                loader,
                new Class<?>[] {Connection.class},
                (proxy, method, arguments) ->
                    switch (method.getName()) {
                      case "prepareStatement" -> throw new SQLException("x", sqlState);
                      case "rollback" -> throw ROLLBACK_FAILURE;
                      case "isValid", "getAutoCommit" -> true;
                      case "isClosed", "isReadOnly" -> false;
                      case "getTransactionIsolation" -> Connection.TRANSACTION_READ_COMMITTED;
                      case "getNetworkTimeout" -> 0;
                      case "hashCode" -> System.identityHashCode(proxy);
                      case "equals" -> proxy == arguments[0];
                      case "toString" -> "connection";
                      default -> null;
                    });
    return (DataSource)
        Proxy.newProxyInstance(
            loader,
            new Class<?>[] {DataSource.class},
            (proxy, method, arguments) ->
                switch (method.getName()) {
                  case "getConnection" -> connection;
                  case "getLoginTimeout" -> 0;
                  case "hashCode" -> System.identityHashCode(proxy);
                  case "equals" -> proxy == arguments[0];
                  case "toString" -> "data source";
                  default -> null;
                });
  }
}
