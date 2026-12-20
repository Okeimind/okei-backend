package io.github.okeimind.audit.verify;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Regras de tempo da âncora, com os parâmetros do verificador.
 *
 * <ul>
 *   <li>janela: {@code |genTime - created_at| <= maxStampDelay}, a distância absoluta, porque a TSA
 *       pode truncar o {@code genTime} no segundo e o relógio dela pode estar atrás do relógio do
 *       job;
 *   <li>ordem: o {@code genTime} não volta com o id;
 *   <li>lacuna: intervalo entre {@code genTime} consecutivos acima de {@code gapLimit};
 *   <li>evento retroativo: {@code occurred_at} mais de {@code gapLimit} antes do {@code genTime} do
 *       primeiro checkpoint que o cobre.
 * </ul>
 */
final class GenTimeRules {

  private final Duration maxStampDelay;
  private final Duration gapLimit;

  GenTimeRules(VerifierOptions options) {
    Objects.requireNonNull(options, "options");
    this.maxStampDelay = options.maxStampDelay();
    this.gapLimit = options.gapLimit();
  }

  /**
   * O {@code genTime} está a até {@code maxStampDelay} do {@code created_at}, nos dois sentidos.
   */
  boolean withinWindow(Instant createdAt, Instant genTime) {
    return Duration.between(createdAt, genTime).abs().compareTo(maxStampDelay) <= 0;
  }

  /** O {@code genTime} voltou em relação ao do checkpoint anterior. */
  boolean outOfOrder(Instant previousGenTime, Instant genTime) {
    return genTime.isBefore(previousGenTime);
  }

  /** O intervalo entre os dois {@code genTime}, quando passa do {@code gapLimit}. */
  Optional<Duration> gap(Instant previousGenTime, Instant genTime) {
    Duration interval = Duration.between(previousGenTime, genTime);
    return interval.compareTo(gapLimit) > 0 ? Optional.of(interval) : Optional.empty();
  }

  /** O evento ocorreu mais de {@code gapLimit} antes do {@code genTime} que o cobre. */
  boolean retroactive(Instant occurredAt, Instant coveringGenTime) {
    return Duration.between(occurredAt, coveringGenTime).compareTo(gapLimit) > 0;
  }
}
