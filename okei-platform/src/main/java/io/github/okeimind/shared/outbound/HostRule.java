package io.github.okeimind.shared.outbound;

/**
 * Restrição de nomes de um cliente, conferida a cada conexão, antes da consulta de DNS. Soma com a
 * política de endereços e nunca a substitui: o nome permitido ainda precisa resolver só para
 * endereço aprovado.
 */
@FunctionalInterface
public interface HostRule {

  /** Se o cliente pode falar com o host, em ASCII e minúsculas. */
  boolean permits(String host);

  /** Sem restrição de nome. */
  static HostRule any() {
    return host -> true;
  }
}
