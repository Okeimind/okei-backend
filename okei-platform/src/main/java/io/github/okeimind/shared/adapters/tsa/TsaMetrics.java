package io.github.okeimind.shared.adapters.tsa;

import io.github.okeimind.shared.TimestampEnvironment;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Métricas da TSA no Micrometer.
 *
 * <ul>
 *   <li>{@code okei.tsa.skew.seconds}: último desvio {@code genTime} menos o relógio da aplicação,
 *       em segundos, com os rótulos {@code environment} e {@code outcome}. É um medidor (gauge),
 *       porque o desvio pode ser negativo.
 *   <li>{@code okei.tsa.requests}: pedidos por {@code environment}, {@code outcome} e {@code
 *       reason}; o {@code reason} é o motivo da recusa quando o resultado é {@code invalid} e
 *       {@code none} nos outros.
 * </ul>
 *
 * Nenhum rótulo leva URL, resumo, credencial ou identificador de tenant.
 */
final class TsaMetrics {

  static final String SKEW = "okei.tsa.skew.seconds";
  static final String REQUESTS = "okei.tsa.requests";
  static final String NO_REASON = "none";

  /** Resultados de um pedido, nos valores do rótulo {@code outcome}. */
  enum Outcome {
    OK("ok"),
    UNAVAILABLE("unavailable"),
    REJECTED("rejected"),
    INVALID("invalid"),
    NOT_CONFIGURED("not_configured");

    private final String value;

    Outcome(String value) {
      this.value = value;
    }

    String value() {
      return value;
    }
  }

  private final MeterRegistry registry;
  private final Map<String, AtomicLong> skews = new ConcurrentHashMap<>();

  TsaMetrics(MeterRegistry registry) {
    this.registry = registry;
  }

  void request(TimestampEnvironment environment, Outcome outcome, String reason) {
    Counter.builder(REQUESTS)
        .description("Pedidos de carimbo do tempo")
        .tag("environment", environment.value())
        .tag("outcome", outcome.value())
        .tag("reason", outcome == Outcome.INVALID ? reason : NO_REASON)
        .register(registry)
        .increment();
  }

  void skew(TimestampEnvironment environment, Outcome outcome, Duration skew) {
    AtomicLong cell =
        skews.computeIfAbsent(
            environment.value() + "/" + outcome.value(),
            key -> {
              AtomicLong created = new AtomicLong(Double.doubleToLongBits(0.0));
              Gauge.builder(SKEW, created, value -> Double.longBitsToDouble(value.get()))
                  .description("Desvio entre o genTime do carimbo e o relógio da aplicação")
                  .tag("environment", environment.value())
                  .tag("outcome", outcome.value())
                  .register(registry);
              return created;
            });
    cell.set(Double.doubleToLongBits(skew.toMillis() / 1000.0));
  }
}
