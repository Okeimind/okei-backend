package io.github.okeimind.shared;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Separa a falha em que o banco não respondeu daquela em que ele respondeu com um erro. Na primeira
 * entram a conexão que caiu ou não abriu, a espera vencida por uma conexão do pool e o servidor que
 * está saindo do ar.
 */
public final class DatabaseConnectionLoss {

  private DatabaseConnectionLoss() {}

  /** A primeira {@link SQLException} da cadeia de causas, se foi por falta de resposta. */
  public static Optional<SQLException> in(@Nullable Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql) {
        return sql instanceof SQLTransientConnectionException || isLoss(sql.getSQLState())
            ? Optional.of(sql)
            : Optional.empty();
      }
    }
    return Optional.empty();
  }

  /**
   * Sem estado, a falha é do pool, porque a do servidor sempre traz um. A classe 08 é a da conexão,
   * e a 57P, a do servidor que encerra a sessão ou ainda não aceita uma.
   */
  public static boolean isLoss(@Nullable String sqlState) {
    return sqlState == null || sqlState.startsWith("08") || sqlState.startsWith("57P");
  }
}
