package io.github.okeimind.envelopes.internal;

import io.github.okeimind.shared.TableAccessException;
import java.sql.SQLException;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;

/**
 * Tradução das falhas do JDBC nos repositórios do módulo. A exceção do driver nunca sai: ela traz a
 * linha inteira na mensagem quando uma restrição recusa a gravação.
 */
final class JdbcFailures {

  private JdbcFailures() {}

  static <T> T guarded(String table, String operation, Supplier<T> action) {
    try {
      return action.get();
    } catch (DataAccessException e) {
      throw new TableAccessException(table, operation, sqlStateOf(e));
    }
  }

  private static String sqlStateOf(DataAccessException e) {
    for (Throwable cause = e; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql && sql.getSQLState() != null) {
        return sql.getSQLState();
      }
    }
    return "unknown";
  }
}
