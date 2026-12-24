package io.github.okeimind.shared;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Gauge com o instante da última execução concluída de um controle periódico, em segundos inteiros
 * desde a época.
 *
 * <p>O gauge só entra no registro com o primeiro instante conhecido. Antes disso a série não
 * existe: um zero seria lido como uma conclusão em 1970, e o alerta por idade dispararia em toda
 * subida.
 */
public final class LastSuccessGauge {

  private final MeterRegistry registry;
  private final String name;
  private final String description;
  private final Tags tags;
  private final AtomicLong seconds = new AtomicLong();
  private boolean known;

  public LastSuccessGauge(MeterRegistry registry, String name, String description, Tags tags) {
    this.registry = Objects.requireNonNull(registry, "registry");
    this.name = Objects.requireNonNull(name, "name");
    this.description = Objects.requireNonNull(description, "description");
    this.tags = Objects.requireNonNull(tags, "tags");
  }

  /** Publica o instante, mesmo que seja anterior ao atual. */
  public synchronized void set(Instant at) {
    seconds.set(at.getEpochSecond());
    if (!known) {
      known = true;
      Gauge.builder(name, seconds, AtomicLong::get)
          .description(description)
          .tags(tags)
          .strongReference(true)
          .register(registry);
    }
  }

  /** Publica o instante só se nenhum outro é conhecido ou se ele é posterior ao atual. */
  public synchronized void advance(Instant at) {
    if (!known || at.getEpochSecond() > seconds.get()) {
      set(at);
    }
  }

  /** Publica o instante só se nenhum outro é conhecido. */
  public synchronized void setIfUnknown(Instant at) {
    if (!known) {
      set(at);
    }
  }
}
