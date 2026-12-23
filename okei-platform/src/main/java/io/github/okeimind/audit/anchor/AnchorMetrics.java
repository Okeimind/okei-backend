package io.github.okeimind.audit.anchor;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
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
 *       e 0 sem ela.
 * </ul>
 *
 * <p>O log traz o ambiente, o id do checkpoint e o motivo; nunca o objeto, o carimbo, os escopos, a
 * chave da WORM nem o payload.
 */
public final class AnchorMetrics {

  static final String ALERTS = "okei.anchor.alerts";
  static final String HALTED = "okei.anchor.halted";

  private static final Logger LOG = LoggerFactory.getLogger(AnchorMetrics.class);

  private final Map<String, Map<AnchorAlert, Counter>> counters = new HashMap<>();
  private final Map<String, AtomicInteger> halted = new HashMap<>();

  public AnchorMetrics(MeterRegistry registry) {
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
}
