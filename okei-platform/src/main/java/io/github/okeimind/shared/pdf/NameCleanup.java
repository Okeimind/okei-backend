package io.github.okeimind.shared.pdf;

import java.time.Duration;

/**
 * Quando a memória dos nomes lidos é limpa com carga contínua ({@link BoundedPdf#open}).
 *
 * @param pendingAbove volume de nomes, em bytes, acima do qual as aberturas novas esperam os
 *     documentos abertos fecharem para a limpeza rodar
 * @param longestWait quanto uma abertura espera antes de ser recusada
 */
public record NameCleanup(long pendingAbove, Duration longestWait) {

  public NameCleanup {
    if (pendingAbove < 1 || longestWait.isNegative() || longestWait.isZero()) {
      throw new IllegalArgumentException("PDF name cleanup limits must be positive");
    }
  }
}
