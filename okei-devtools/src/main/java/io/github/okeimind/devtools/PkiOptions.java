package io.github.okeimind.devtools;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;

/**
 * Parâmetros da geração da AC de teste.
 *
 * <p>O início da validade de todos os certificados é o instante do {@code clock}, truncado em
 * segundos. Com um relógio simulado e uma {@code leafValidity} curta, o chamador consegue produzir
 * certificados vencidos.
 *
 * @param clock fonte do instante de emissão
 * @param crlBaseUri endereço base do servidor de LCR, gravado nos certificados (por exemplo {@code
 *     http://localhost:18319})
 * @param caValidity validade da raiz e da intermediária
 * @param leafValidity validade dos certificados de selo e de TSA
 */
public record PkiOptions(Clock clock, URI crlBaseUri, Duration caValidity, Duration leafValidity) {

  public static final Duration DEFAULT_CA_VALIDITY = Duration.ofDays(3650);
  public static final Duration DEFAULT_LEAF_VALIDITY = Duration.ofDays(365);

  public PkiOptions {
    Objects.requireNonNull(clock, "clock");
    Objects.requireNonNull(crlBaseUri, "crlBaseUri");
    requirePositive(caValidity, "caValidity");
    requirePositive(leafValidity, "leafValidity");
    if (!"http".equals(crlBaseUri.getScheme()) || crlBaseUri.getHost() == null) {
      throw new IllegalArgumentException("crlBaseUri must be an http URI with a host");
    }
  }

  /** Validades padrão: dez anos para a AC e um ano para os certificados finais. */
  public PkiOptions(Clock clock, URI crlBaseUri) {
    this(clock, crlBaseUri, DEFAULT_CA_VALIDITY, DEFAULT_LEAF_VALIDITY);
  }

  /** URL da LCR emitida pela raiz, que cobre a intermediária. */
  public URI rootCrlUri() {
    return CrlPublisher.rootCrlUri(crlBaseUri);
  }

  /** URL da LCR emitida pela intermediária, que cobre o selo e a TSA. */
  public URI intermediateCrlUri() {
    return CrlPublisher.intermediateCrlUri(crlBaseUri);
  }

  private static void requirePositive(Duration duration, String name) {
    Objects.requireNonNull(duration, name);
    if (duration.isNegative() || duration.isZero()) {
      throw new IllegalArgumentException(name + " must be positive");
    }
  }
}
