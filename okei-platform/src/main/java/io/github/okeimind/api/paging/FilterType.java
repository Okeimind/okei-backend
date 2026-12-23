package io.github.okeimind.api.paging;

/** Tipo do valor de um filtro de listagem. */
public enum FilterType {
  /**
   * Texto comparado por igualdade exata no banco, com o valor ligado como parâmetro: sem {@code
   * LIKE}, sem expressão regular, sem busca parcial e sem mudar caixa, acento ou espaço.
   */
  TEXT
}
