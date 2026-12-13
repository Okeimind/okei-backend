package io.github.okeimind.shared;

/**
 * Falha de leitura ou gravação numa tabela. Leva só a tabela, a operação e o SQLSTATE: a exceção do
 * JDBC não é anexada, porque o detalhe do PostgreSQL numa violação de restrição ("Failing row
 * contains") traz a linha inteira, com texto cifrado, chave de armazenamento, referência do
 * integrador e texto livre.
 */
public final class TableAccessException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  private final String table;
  private final String operation;
  private final String sqlState;

  public TableAccessException(String table, String operation, String sqlState) {
    super(table + " " + operation + " failed with SQLSTATE " + sqlState);
    this.table = table;
    this.operation = operation;
    this.sqlState = sqlState;
  }

  public String table() {
    return table;
  }

  public String operation() {
    return operation;
  }

  /** SQLSTATE do PostgreSQL, ou {@code unknown}. */
  public String sqlState() {
    return sqlState;
  }
}
