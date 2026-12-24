package io.github.okeimind.shared;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Anomalia de relógio de um controle periódico: um instante gravado por ele está no futuro, porque
 * o relógio estava adiantado e foi corrigido, ou porque alguém mexeu no estado.
 *
 * <p>O controle não para por isso: {@link #elapsed} conta o tempo negativo como vencido. Cada
 * execução que encontra a anomalia soma um em {@value #METRIC} e grava uma linha de log, só com o
 * nome do controle, sem o instante.
 */
public final class ClockAnomaly {

  public static final String METRIC = "okei.security.control.clock.anomaly";

  private static final Logger LOG = LoggerFactory.getLogger(ClockAnomaly.class);

  private final String control;
  private final Counter counter;

  public ClockAnomaly(MeterRegistry registry, String control) {
    this.control = control;
    this.counter =
        Counter.builder(METRIC)
            .description("Execuções que acharam um instante gravado no futuro")
            .tag("control", control)
            .register(registry);
  }

  public void record() {
    counter.increment();
    LOG.warn("security control clock anomaly: control={}", control);
  }

  /** O prazo contado de {@code since} venceu. Um {@code since} no futuro conta como vencido. */
  public static boolean elapsed(Instant since, Instant now, Duration limit) {
    return since.isAfter(now) || Duration.between(since, now).compareTo(limit) >= 0;
  }
}
