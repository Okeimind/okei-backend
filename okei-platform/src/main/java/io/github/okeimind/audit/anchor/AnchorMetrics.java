package io.github.okeimind.audit.anchor;

import io.github.okeimind.shared.ClockAnomaly;
import io.github.okeimind.shared.ControlRuns;
import io.github.okeimind.shared.LastSuccessGauge;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.time.Clock;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Alertas e estado da parada da âncora, em métrica e em log estruturado.
 *
 * <ul>
 *   <li>{@code okei.anchor.alerts}: contador com os rótulos {@code alert} (os quatro de {@link
 *       AnchorAlert}) e {@code environment}, e nenhum outro;
 *   <li>{@code okei.anchor.halted}: gauge por {@code environment}, 1 com parada sem reconhecimento
 *       e 0 sem ela;
 *   <li>{@code okei.anchor.checkpoint.last.success} e {@code okei.anchor.conference.last.success}:
 *       gauges por {@code environment} com o instante do último checkpoint gravado e o da última
 *       conferência concluída, em segundos desde a época. Sem nenhum conhecido, a série não existe.
 * </ul>
 *
 * <p>O log traz o ambiente, o id do checkpoint e o motivo; nunca o objeto, o carimbo, os escopos, a
 * chave da WORM nem o payload.
 */
public final class AnchorMetrics {

  static final String ALERTS = "okei.anchor.alerts";
  static final String HALTED = "okei.anchor.halted";
  static final String CHECKPOINT_LAST_SUCCESS = "okei.anchor.checkpoint.last.success";
  static final String CONFERENCE_LAST_SUCCESS = "okei.anchor.conference.last.success";

  private static final Logger LOG = LoggerFactory.getLogger(AnchorMetrics.class);

  private final Map<String, Map<AnchorAlert, Counter>> counters = new HashMap<>();
  private final Map<String, AtomicInteger> halted = new HashMap<>();
  private final Map<String, LastSuccessGauge> checkpoints = new HashMap<>();
  private final Map<String, LastSuccessGauge> conferences = new HashMap<>();

  private final Clock clock;
  private final ClockAnomaly checkpointClock;
  private final ClockAnomaly conferenceClock;

  public AnchorMetrics(MeterRegistry registry, Clock clock) {
    this.clock = clock;
    this.checkpointClock = new ClockAnomaly(registry, "checkpoint");
    this.conferenceClock = new ClockAnomaly(registry, "conference");
    for (String environment : CheckpointWorm.ENVIRONMENTS) {
      Map<AnchorAlert, Counter> byAlert = new EnumMap<>(AnchorAlert.class);
      for (AnchorAlert alert : AnchorAlert.values()) {
        byAlert.put(
            alert,
            Counter.builder(ALERTS)
                .description("Alertas da âncora da trilha")
                .tag("alert", alert.value())
                .tag("environment", environment)
                .register(registry));
      }
      counters.put(environment, byAlert);
      AtomicInteger state = new AtomicInteger();
      halted.put(environment, state);
      Gauge.builder(HALTED, state, AtomicInteger::get)
          .description("Parada da âncora sem reconhecimento (1) ou sem parada (0)")
          .tag("environment", environment)
          .register(registry);
      Tags tags = Tags.of("environment", environment);
      checkpoints.put(
          environment,
          new LastSuccessGauge(
              registry,
              clock,
              CHECKPOINT_LAST_SUCCESS,
              "Instante do último checkpoint gravado, em segundos desde a época",
              tags));
      conferences.put(
          environment,
          new LastSuccessGauge(
              registry,
              clock,
              CONFERENCE_LAST_SUCCESS,
              "Instante da última conferência diária concluída, em segundos desde a época",
              tags));
    }
  }

  /** Conta o alerta e grava a linha de log, só com ambiente, id do checkpoint e motivo. */
  void alert(
      String environment, AnchorAlert alert, long checkpointId, @Nullable HaltReason reason) {
    counters.get(environment).get(alert).increment();
    LOG.warn(
        "anchor alert: alert={} environment={} checkpoint_id={} reason={}",
        alert.value(),
        environment,
        checkpointId,
        reason == null ? "none" : reason.value());
  }

  /** Conta o alerta e grava a linha de log com um motivo que não é de parada. */
  void alert(String environment, AnchorAlert alert, long checkpointId, String reason) {
    counters.get(environment).get(alert).increment();
    LOG.warn(
        "anchor alert: alert={} environment={} checkpoint_id={} reason={}",
        alert.value(),
        environment,
        checkpointId,
        reason);
  }

  /** Estado da parada do ambiente. */
  void halted(String environment, boolean value) {
    halted.get(environment).set(value ? 1 : 0);
  }

  /** Esta instância gravou um checkpoint do ambiente neste instante. */
  void checkpointed(String environment, Instant at) {
    checkpoints.get(environment).concluded(at);
  }

  /**
   * O último checkpoint do ambiente, achado no banco, conta com o {@code created_at} dele. No
   * futuro além da tolerância, não é publicado e conta como anomalia de relógio: até ele passar
   * nenhum outro checkpoint é devido, e a âncora parada pareceria recente.
   */
  void checkpointFound(String environment, Instant createdAt) {
    if (ClockAnomaly.ahead(createdAt, clock.instant())) {
      checkpointClock.record();
    } else {
      checkpoints.get(environment).restored(createdAt);
    }
  }

  /**
   * A última conferência concluída do ambiente, achada no banco na subida. O tempo decorrido é o
   * que o banco calculou, e um instante no futuro dele conta como anomalia e não é publicado.
   */
  void conferenceFound(String environment, ControlRuns.Conclusion last) {
    if (ClockAnomaly.ahead(last.elapsed())) {
      conferenceClock.record();
    } else {
      conferences.get(environment).restoredIfUnknown(last.at(), last.elapsed());
    }
  }

  /** A conferência do ambiente terminou neste instante. */
  void conferred(String environment, Instant at) {
    LastSuccessGauge gauge = conferences.get(environment);
    if (gauge.ahead()) {
      conferenceClock.record();
    }
    gauge.concluded(at);
  }
}
