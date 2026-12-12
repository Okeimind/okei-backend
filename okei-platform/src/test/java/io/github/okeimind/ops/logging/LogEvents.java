package io.github.okeimind.ops.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import java.time.Instant;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.slf4j.event.KeyValuePair;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Eventos do Logback montados à mão para os testes do formatter. */
final class LogEvents {

  static final Instant INSTANT = Instant.parse("2026-12-11T13:15:30.123456Z");

  private static final LoggerContext CONTEXT = new LoggerContext();
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private LogEvents() {}

  static LoggingEvent event(
      String message, @Nullable Throwable throwable, Map<String, String> mdc, Object... arguments) {
    LoggingEvent event =
        new LoggingEvent(
            LogEvents.class.getName(),
            CONTEXT.getLogger("io.github.okeimind.envelopes.EnvelopeService"),
            Level.INFO,
            message,
            throwable,
            arguments.length == 0 ? null : arguments);
    event.setInstant(INSTANT);
    event.setThreadName("worker-1");
    event.setMDCPropertyMap(Map.copyOf(mdc));
    return event;
  }

  static LoggingEvent eventOnThread(String threadName, String message, Throwable throwable) {
    LoggingEvent event =
        new LoggingEvent(
            LogEvents.class.getName(),
            CONTEXT.getLogger("io.github.okeimind.envelopes.EnvelopeService"),
            Level.ERROR,
            message,
            throwable,
            null);
    event.setInstant(INSTANT);
    event.setThreadName(threadName);
    event.setMDCPropertyMap(Map.of());
    return event;
  }

  static LoggingEvent eventFrom(String loggerName, String message, Throwable throwable) {
    LoggingEvent event =
        new LoggingEvent(
            LogEvents.class.getName(),
            CONTEXT.getLogger(loggerName),
            Level.ERROR,
            message,
            throwable,
            null);
    event.setInstant(INSTANT);
    event.setThreadName("http-nio-auto-1-exec-1");
    event.setMDCPropertyMap(Map.of());
    return event;
  }

  static LoggingEvent event(String message) {
    return event(message, null, Map.of("request_id", "req-1"));
  }

  static LoggingEvent withPair(LoggingEvent event, String key, Object value) {
    event.addKeyValuePair(new KeyValuePair(key, value));
    return event;
  }

  static JsonNode parse(String line) {
    return JSON.readTree(line);
  }
}
