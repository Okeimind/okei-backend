package io.github.okeimind.ops.logging;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.ThrowableProxy;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.slf4j.event.KeyValuePair;
import org.springframework.boot.json.JsonWriter;
import org.springframework.boot.logging.StackTracePrinter;
import org.springframework.boot.logging.StandardStackTracePrinter;
import org.springframework.boot.logging.structured.StructuredLogFormatter;
import org.springframework.core.env.Environment;

/**
 * Escreve cada evento do Logback como um objeto JSON numa linha, só com os campos da allowlist de
 * {@link LogFields}.
 *
 * <p>Todo valor de texto passa pelo {@link PiiMasker}. A mensagem de uma exceção pode trazer valor
 * de entrada, por isso a exceção sai só com a classe ({@code error_type}) e a pilha sem mensagens
 * ({@code error_stack}). Pares chave e valor do evento e chaves do MDC fora da allowlist não saem.
 *
 * <p>O Spring Boot cria esta classe a partir do nome configurado no {@code StructuredLogEncoder} e
 * passa o {@link Environment}, de onde vem a allowlist.
 */
public final class AllowlistJsonFormatter implements StructuredLogFormatter<ILoggingEvent> {

  private static final JsonWriter<Map<String, Object>> JSON =
      JsonWriter.<Map<String, Object>>standard().withNewLineAtEnd();

  private static final StackTracePrinter STACK_WITHOUT_MESSAGES =
      StandardStackTracePrinter.rootLast()
          .withLineSeparator("\n")
          .withFormatter(throwable -> throwable.getClass().getName());

  private final List<String> allowedFields;

  public AllowlistJsonFormatter(Environment environment) {
    this(LogFields.allowedFields(environment));
  }

  AllowlistJsonFormatter(List<String> allowedFields) {
    this.allowedFields = List.copyOf(Objects.requireNonNull(allowedFields, "allowedFields"));
  }

  /** Campos que saem, na ordem em que saem. */
  public List<String> allowedFields() {
    return allowedFields;
  }

  @Override
  public String format(ILoggingEvent event) {
    Map<String, Object> fields = new LinkedHashMap<>();
    for (String name : allowedFields) {
      String value = valueOf(name, event);
      if (value != null) {
        fields.put(name, value);
      }
    }
    return JSON.writeToString(fields);
  }

  private static @Nullable String valueOf(String name, ILoggingEvent event) {
    return switch (name) {
      case LogFields.TIMESTAMP ->
          DateTimeFormatter.ISO_INSTANT.format(event.getInstant().truncatedTo(ChronoUnit.MILLIS));
      case LogFields.LEVEL -> event.getLevel().toString();
      case LogFields.LOGGER -> masked(event.getLoggerName());
      case LogFields.THREAD -> masked(event.getThreadName());
      case LogFields.MESSAGE -> masked(event.getFormattedMessage());
      case LogFields.ERROR_TYPE -> {
        IThrowableProxy proxy = event.getThrowableProxy();
        yield proxy == null ? null : proxy.getClassName();
      }
      case LogFields.ERROR_STACK -> masked(stackWithoutMessages(event.getThrowableProxy()));
      default -> masked(contextValue(name, event));
    };
  }

  private static @Nullable String stackWithoutMessages(@Nullable IThrowableProxy proxy) {
    if (proxy == null) {
      return null;
    }
    if (proxy instanceof ThrowableProxy live) {
      return STACK_WITHOUT_MESSAGES.printStackTraceToString(live.getThrowable());
    }
    // Evento sem a exceção original (vindo de outro processo): só a classe, sem a mensagem.
    return proxy.getClassName();
  }

  /** Valor de um campo extra: par chave e valor do evento ou, sem ele, chave do MDC. */
  private static @Nullable String contextValue(String name, ILoggingEvent event) {
    List<KeyValuePair> pairs = event.getKeyValuePairs();
    if (pairs != null) {
      for (KeyValuePair pair : pairs) {
        if (name.equals(pair.key) && pair.value != null) {
          return String.valueOf(pair.value);
        }
      }
    }
    Map<String, String> mdc = event.getMDCPropertyMap();
    return mdc == null ? null : mdc.get(name);
  }

  private static @Nullable String masked(@Nullable String value) {
    return value == null ? null : PiiMasker.mask(value);
  }
}
