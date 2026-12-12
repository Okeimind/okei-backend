package io.github.okeimind.privacy;

/**
 * Falha de acesso ao keystore. Leva só a operação e o SQLSTATE: a exceção do JDBC não é anexada,
 * porque o detalhe do PostgreSQL ("Failing row contains") traria a linha inteira, com a {@code
 * wrapped_key}.
 */
public final class KeystoreAccessException extends KeyMaterialException {

  private static final long serialVersionUID = 1L;

  private final String sqlState;

  public KeystoreAccessException(String operation, String sqlState) {
    super("keystore " + operation + " failed with SQLSTATE " + sqlState);
    this.sqlState = sqlState;
  }

  public String sqlState() {
    return sqlState;
  }
}
