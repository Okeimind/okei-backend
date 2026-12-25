package io.github.okeimind.shared;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Anomalia de relógio de um controle periódico: um instante gravado por ele está no futuro além da
 * {@link #TOLERANCE}, porque o relógio estava adiantado e foi corrigido, ou porque alguém mexeu no
 * estado.
 *
 * <p>O controle não para por isso: {@link #elapsed} conta o tempo negativo como vencido. Cada
 * execução que encontra a anomalia soma um em {@value #METRIC} e grava uma linha de log, só com o
 * nome do controle, sem o instante.
 */
public final class ClockAnomaly {

  public static final String METRIC = "okei.security.control.clock.anomaly";

  /**
   * Diferença de relógio que ainda não conta como anomalia. Duas instâncias nunca marcam a mesma
   * hora: um instante até este tanto à frente foi gravado agora pela outra. Fica fixa no código, e
   * só para os controles; as regras de tempo da âncora seguem os limites do verificador da trilha.
   */
  static final Duration TOLERANCE = Duration.ofMinutes(1);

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

  /** O instante está no futuro além da {@link #TOLERANCE}. */
  public static boolean ahead(Instant at, Instant now) {
    return ahead(Duration.between(at, now));
  }

  /** O tempo decorrido, medido por quem leu o instante, é negativo além da {@link #TOLERANCE}. */
  public static boolean ahead(Duration elapsed) {
    return elapsed.compareTo(TOLERANCE.negated()) < 0;
  }

  /**
   * O prazo contado de {@code since} venceu. Um {@code since} no futuro conta como agora dentro da
   * {@link #TOLERANCE} e como vencido além dela.
   */
  public static boolean elapsed(Instant since, Instant now, Duration limit) {
    return elapsed(Duration.between(since, now), limit);
  }

  /** Como {@link #elapsed(Instant, Instant, Duration)}, com o tempo decorrido já medido. */
  public static boolean elapsed(Duration elapsed, Duration limit) {
    return ahead(elapsed) || (elapsed.isNegative() ? Duration.ZERO : elapsed).compareTo(limit) >= 0;
  }
}
