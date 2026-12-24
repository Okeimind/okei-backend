package io.github.okeimind.shared.outbound;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Contador {@code okei.outbound.failures}, com os rótulos {@code client} ({@link OutboundUse}) e
 * {@code reason} ({@link OutboundException.Reason}). Nenhum rótulo leva destino.
 */
final class OutboundMetrics {

  static final String FAILURES = "okei.outbound.failures";

  private final MeterRegistry registry;

  OutboundMetrics(MeterRegistry registry) {
    this.registry = registry;
  }

  void failure(OutboundUse use, OutboundException.Reason reason) {
    Counter.builder(FAILURES)
        .description("Tentativas de saída HTTP que falharam")
        .tag("client", use.value())
        .tag("reason", reason.value())
        .register(registry)
        .increment();
  }
}
