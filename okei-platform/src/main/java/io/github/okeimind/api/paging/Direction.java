package io.github.okeimind.api.paging;

/**
 * Direção da ordem de uma listagem sobre {@code (created_at, id)}. O padrão das listagens é {@link
 * #NEWEST_FIRST}; a listagem que precisa da outra a declara, e o contrato também.
 */
public enum Direction {
  /** Do mais recente para o mais antigo: {@code DESC}, página seguinte com {@code <}. */
  NEWEST_FIRST("DESC", "<"),
  /** Do mais antigo para o mais recente: {@code ASC}, página seguinte com {@code >}. */
  OLDEST_FIRST("ASC", ">");

  private final String order;
  private final String after;

  Direction(String order, String after) {
    this.order = order;
    this.after = after;
  }

  /** Palavra da ordem no SQL. */
  String order() {
    return order;
  }

  /** Operador da comparação de linha que pega o que vem depois da posição. */
  String after() {
    return after;
  }
}
