package io.github.okeimind.shared.outbound;

import java.time.Duration;

/**
 * Tetos dos prazos e dos recursos de cada cliente de saída, conferidos na subida fora do modo
 * local. A mensagem traz a propriedade e o teto, sem o valor configurado.
 */
public final class Ceilings {

  /** Consultas de DNS simultâneas de um cliente. Cada uma ocupa uma thread da plataforma. */
  public static final int MAX_LOOKUPS = 64;

  /** Conexões abertas de um cliente. */
  public static final int MAX_CONNECTIONS = 256;

  /** Teto de qualquer prazo, também no modo local: a soma de dois ainda cabe em nanossegundos. */
  private static final Duration MAX_TIMEOUT = Duration.ofDays(1);

  private Ceilings() {}

  /** Recusa, em qualquer modo, o prazo que o cliente não consegue contar. */
  public static void requireCountable(String property, Duration value) {
    if (value.compareTo(MAX_TIMEOUT) > 0) {
      throw new IllegalArgumentException(property + " must be at most 1 day");
    }
  }

  public static void require(String property, Duration value, Duration ceiling) {
    if (value.compareTo(ceiling) > 0) {
      throw refused(property, ceiling.toSeconds() + "s");
    }
  }

  public static void require(String property, int value, int ceiling) {
    if (value > ceiling) {
      throw refused(property, Integer.toString(ceiling));
    }
  }

  private static IllegalStateException refused(String property, String ceiling) {
    return new IllegalStateException(
        "Refusing to start: "
            + property
            + " must be at most "
            + ceiling
            + " outside the local mode");
  }
}
