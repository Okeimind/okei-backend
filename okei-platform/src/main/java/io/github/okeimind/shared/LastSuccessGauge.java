package io.github.okeimind.shared;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Gauge com o instante da última execução concluída de um controle periódico, em segundos inteiros
 * desde a época.
 *
 * <p>O gauge só entra no registro com o primeiro instante conhecido. Antes disso a série não
 * existe: um zero seria lido como uma conclusão em 1970, e o alerta por idade dispararia em toda
 * subida.
 *
 * <p>Ele nunca publica um instante no futuro, que faria um controle parado parecer recente. O
 * instante gravado que está no futuro além da {@link ClockAnomaly#TOLERANCE} é ignorado, e dentro
 * dela vale agora. A conclusão marcada com o relógio adiantado só se revela quando o relógio é
 * corrigido, e por isso cada instante guarda também a idade medida pelo relógio monotônico do
 * registro: se o relógio volta, o valor passa a ser agora menos essa idade.
 */
public final class LastSuccessGauge {

  /** O instante, a idade dele quando chegou aqui e a leitura do relógio monotônico na hora. */
  private record Known(Instant at, Duration age, long monotonic) {}

  private final MeterRegistry registry;
  private final Clock clock;
  private final String name;
  private final String description;
  private final Tags tags;
  private @Nullable Known known;

  public LastSuccessGauge(
      MeterRegistry registry, Clock clock, String name, String description, Tags tags) {
    this.registry = Objects.requireNonNull(registry, "registry");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.name = Objects.requireNonNull(name, "name");
    this.description = Objects.requireNonNull(description, "description");
    this.tags = Objects.requireNonNull(tags, "tags");
  }

  /** Uma execução deste processo terminou agora, em {@code at}. O valor não volta no tempo. */
  public synchronized void concluded(Instant at) {
    advance(at, Duration.between(at, clock.instant()));
  }

  /** Avança para {@code at}, com a idade medida por quem o leu; idade negativa vale zero. */
  private void advance(Instant at, Duration elapsed) {
    Known current = known;
    if (current != null
        && (at.equals(current.at()) || at.isBefore(published(current, clock.instant())))) {
      return;
    }
    known = new Known(at, elapsed.isNegative() ? Duration.ZERO : elapsed, monotonic());
    if (current == null) {
      Gauge.builder(name, this, LastSuccessGauge::value)
          .description(description)
          .tags(tags)
          .strongReference(true)
          .register(registry);
    }
  }

  /** Um instante lido do estado gravado. No futuro além da tolerância, é ignorado. */
  public synchronized void restored(Instant at) {
    restored(at, Duration.between(at, clock.instant()));
  }

  /**
   * Um instante gravado pelo banco, com o tempo decorrido que a mesma consulta calculou: o relógio
   * da aplicação não decide se ele está no futuro.
   */
  public synchronized void restored(Instant at, Duration elapsed) {
    if (!ClockAnomaly.ahead(elapsed)) {
      advance(at, elapsed);
    }
  }

  /** Um instante lido do estado gravado, só se nenhum outro é conhecido. */
  public synchronized void restoredIfUnknown(Instant at) {
    if (known == null) {
      restored(at);
    }
  }

  /** Como {@link #restored(Instant, Duration)}, só se nenhum outro instante é conhecido. */
  public synchronized void restoredIfUnknown(Instant at, Duration elapsed) {
    if (known == null) {
      restored(at, elapsed);
    }
  }

  /** O último instante conhecido foi marcado com um relógio que estava adiantado. */
  public synchronized boolean ahead() {
    return known != null && ClockAnomaly.ahead(known.at(), clock.instant());
  }

  private synchronized double value() {
    Known current = known;
    return current == null ? Double.NaN : published(current, clock.instant()).getEpochSecond();
  }

  private Instant published(Known current, Instant now) {
    Instant byAge = now.minus(current.age()).minusNanos(monotonic() - current.monotonic());
    if (byAge.isBefore(current.at().minus(ClockAnomaly.TOLERANCE))) {
      return byAge;
    }
    return current.at().isAfter(now) ? now : current.at();
  }

  private long monotonic() {
    return registry.config().clock().monotonicTime();
  }
}
