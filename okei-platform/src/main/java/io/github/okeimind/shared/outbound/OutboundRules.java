package io.github.okeimind.shared.outbound;

import java.util.Set;

/**
 * Regras da saída que valem na leitura da URL e na conexão.
 *
 * @param ports portas aceitas
 * @param maxUrlLength comprimento máximo da URL, em caracteres
 * @param localMode se a aplicação está no modo local; os nomes reservados só são aceitos nele
 * @param loopback se o loopback está liberado, em qualquer porta e também por {@code http}; só no
 *     modo local
 */
public record OutboundRules(
    Set<Integer> ports, int maxUrlLength, boolean localMode, boolean loopback) {

  public OutboundRules {
    ports = Set.copyOf(ports);
    if (ports.isEmpty() || ports.stream().anyMatch(port -> port < 1 || port > 65_535)) {
      throw new IllegalArgumentException("okei.outbound.ports must list ports from 1 to 65535");
    }
    if (maxUrlLength < 1) {
      throw new IllegalArgumentException("okei.outbound.max-url-length must be positive");
    }
    if (loopback && !localMode) {
      throw new IllegalStateException(
          LoopbackReleaseGuard.PROPERTY + " is only for the local mode");
    }
  }
}
