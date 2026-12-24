package io.github.okeimind.shared.adapters.worm;

import io.github.okeimind.shared.InvalidWormKeyException;

/** Regra do prefixo de listagem, a mesma em todo adaptador da WORM. */
final class WormPrefixes {

  private WormPrefixes() {}

  /**
   * Confere o prefixo; o vazio lista tudo.
   *
   * @throws InvalidWormKeyException se o prefixo não pode começar uma chave válida
   */
  static void requireValid(String prefix) {
    if (!prefix.isEmpty()
        && (prefix.startsWith("/") || prefix.contains("..") || !prefix.matches("[a-z0-9_./-]+"))) {
      throw new InvalidWormKeyException();
    }
  }
}
