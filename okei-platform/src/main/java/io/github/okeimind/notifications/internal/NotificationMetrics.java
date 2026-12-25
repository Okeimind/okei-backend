package io.github.okeimind.notifications.internal;

import io.github.okeimind.notifications.NotificationChannel;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Map;

/**
 * Contador {@code okei.notifications.sent}: uma contagem por resposta da porta, com os rótulos
 * {@code channel} e {@code result}, de lista fechada, e nenhum outro.
 */
final class NotificationMetrics {

  static final String SENT = "okei.notifications.sent";

  /** Resposta da porta a um envio. */
  enum Result {
    ACCEPTED("accepted"),
    REJECTED("rejected"),
    UNAVAILABLE("unavailable");

    private final String value;

    Result(String value) {
      this.value = value;
    }
  }

  private final Map<NotificationChannel, Map<Result, Counter>> counters =
      new EnumMap<>(NotificationChannel.class);

  NotificationMetrics(MeterRegistry registry) {
    for (NotificationChannel channel : NotificationChannel.values()) {
      Map<Result, Counter> byResult = new EnumMap<>(Result.class);
      for (Result result : Result.values()) {
        byResult.put(
            result,
            Counter.builder(SENT)
                .description("Respostas dos provedores de notificação")
                .tag("channel", channel.value())
                .tag("result", result.value)
                .register(registry));
      }
      counters.put(channel, byResult);
    }
  }

  void count(NotificationChannel channel, Result result) {
    counters.get(channel).get(result).increment();
  }
}
