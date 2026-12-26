package io.github.okeimind.privacy;

import io.github.okeimind.shared.DatabaseConnectionLoss;
import io.github.okeimind.shared.TemporarilyUnavailable;

/**
 * Falha de acesso ao keystore. Leva só a operação e o SQLSTATE: a exceção do JDBC não é anexada,
 * porque o detalhe do PostgreSQL ("Failing row contains") traria a linha inteira, com a {@code
 * wrapped_key}.
 */
public final class KeystoreAccessException extends KeyMaterialException
    implements TemporarilyUnavailable {

  private static final long serialVersionUID = 1L;

  private final String sqlState;

  /** Sem estado na falha original, que é a do pool. */
  public static final String UNKNOWN = "unknown";

  private static final String LOCK_NOT_AVAILABLE = "55P03";

  public KeystoreAccessException(String operation, String sqlState) {
    super("keystore " + operation + " failed with SQLSTATE " + sqlState);
    this.sqlState = sqlState;
  }

  public String sqlState() {
    return sqlState;
  }

  /** A partição da chave está presa por outra sessão, em geral a da reescrita diária. */
  public boolean isLockNotAvailable() {
    return LOCK_NOT_AVAILABLE.equals(sqlState);
  }

  @Override
  public boolean isTemporarilyUnavailable() {
    return UNKNOWN.equals(sqlState)
        || isLockNotAvailable()
        || DatabaseConnectionLoss.isLoss(sqlState);
  }
}
