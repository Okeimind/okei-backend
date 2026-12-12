package io.github.okeimind.ops.logging;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.ThrowableProxy;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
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
 * ({@code error_stack}). Quando um logger põe a mensagem da exceção do evento no texto da mensagem,
 * como o Tomcat faz com {@code e.getMessage()}, ela é trocada pelo nome da classe da exceção; isso
 * vale para a exceção, as causas e as suprimidas, na mensagem e nos campos de contexto, e só para
 * mensagens com 4 caracteres ou mais. Pares chave e valor do evento e chaves do MDC fora da
 * allowlist não saem.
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

  private static final String TOMCAT_LOGGERS = "org.apache.catalina.";

  private static final String SERVLET_EXCEPTION = "jakarta.servlet.ServletException";

  /** Texto {@code standardWrapper.serviceExceptionRoot} do {@code StandardWrapperValve}. */
  private static final Pattern SERVLET_EXCEPTION_ROOT =
      Pattern.compile(
          "Servlet\\.service\\(\\) for servlet \\[.*?\\] in context with path \\[.*?\\]"
              + " threw exception \\[(.*)\\] with root cause",
          Pattern.DOTALL);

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
    ExceptionMessages messages = ExceptionMessages.of(event.getThrowableProxy());
    Map<String, Object> fields = new LinkedHashMap<>();
    for (String name : allowedFields) {
      String value = valueOf(name, event);
      if (value != null) {
        fields.put(name, isTrusted(name) ? value : PiiMasker.mask(replaced(name, value, messages)));
      }
    }
    return JSON.writeToString(fields);
  }

  private static @Nullable String valueOf(String name, ILoggingEvent event) {
    return switch (name) {
      case LogFields.TIMESTAMP ->
          DateTimeFormatter.ISO_INSTANT.format(event.getInstant().truncatedTo(ChronoUnit.MILLIS));
      case LogFields.LEVEL -> event.getLevel().toString();
      case LogFields.LOGGER -> event.getLoggerName();
      case LogFields.THREAD -> event.getThreadName();
      case LogFields.MESSAGE -> withoutServletExceptionMessage(event);
      case LogFields.ERROR_TYPE -> {
        IThrowableProxy proxy = event.getThrowableProxy();
        yield proxy == null ? null : proxy.getClassName();
      }
      case LogFields.ERROR_STACK -> stackWithoutMessages(event.getThrowableProxy());
      default -> contextValue(name, event);
    };
  }

  /**
   * O Tomcat registra a {@code ServletException} que sai da cadeia de filtros e do servlet com a
   * mensagem dela no texto e só a causa raiz como exceção do evento. Quando a mensagem não vem da
   * causa raiz, ela não está na cadeia do evento; por isso o trecho entre colchetes desse texto
   * vira o nome da classe.
   */
  private static String withoutServletExceptionMessage(ILoggingEvent event) {
    String message = event.getFormattedMessage();
    if (message == null || !event.getLoggerName().startsWith(TOMCAT_LOGGERS)) {
      return message;
    }
    Matcher matcher = SERVLET_EXCEPTION_ROOT.matcher(message);
    if (!matcher.matches()) {
      return message;
    }
    return message.substring(0, matcher.start(1))
        + SERVLET_EXCEPTION
        + message.substring(matcher.end(1));
  }

  /**
   * Troca a mensagem da exceção pelo nome da classe só na mensagem e nos campos de contexto (MDC e
   * pares chave e valor), que podem levar valor de entrada. Logger, thread e pilha vêm do código e
   * ficam como estão.
   */
  private static String replaced(String name, String value, ExceptionMessages messages) {
    return switch (name) {
      case LogFields.LOGGER, LogFields.THREAD, LogFields.ERROR_STACK -> value;
      default -> messages.replaceIn(value);
    };
  }

  /**
   * Campos que saem sem máscara: instante, nível e classe da exceção não levam valor de entrada.
   */
  private static boolean isTrusted(String name) {
    return LogFields.TIMESTAMP.equals(name)
        || LogFields.LEVEL.equals(name)
        || LogFields.ERROR_TYPE.equals(name);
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

  /**
   * Mensagens da exceção do evento, das causas e das suprimidas, cada uma ligada ao nome da classe
   * que a substitui no texto.
   */
  private record ExceptionMessages(@Nullable Pattern pattern, Map<String, String> classByMessage) {

    /**
     * Mensagem mais curta que isto não é trocada: uma letra ou uma sigla aparece em qualquer texto
     * e deixaria a linha ilegível. O código de uso único tem 6 caracteres e continua trocado.
     */
    private static final int MIN_REPLACED_LENGTH = 4;

    static ExceptionMessages of(@Nullable IThrowableProxy proxy) {
      if (proxy == null) {
        return new ExceptionMessages(null, Map.of());
      }
      Map<String, String> classByMessage = new HashMap<>();
      Set<IThrowableProxy> seen = Collections.newSetFromMap(new IdentityHashMap<>());
      Deque<IThrowableProxy> pending = new ArrayDeque<>();
      pending.add(proxy);
      while (!pending.isEmpty()) {
        IThrowableProxy current = pending.poll();
        if (!seen.add(current)) {
          continue;
        }
        add(classByMessage, current.getMessage(), current.getClassName());
        if (current instanceof ThrowableProxy live) {
          add(classByMessage, live.getThrowable().getLocalizedMessage(), current.getClassName());
        }
        if (current.getCause() != null) {
          pending.add(current.getCause());
        }
        IThrowableProxy[] suppressed = current.getSuppressed();
        if (suppressed != null) {
          pending.addAll(Arrays.asList(suppressed));
        }
      }
      return new ExceptionMessages(patternOf(classByMessage), classByMessage);
    }

    /** Troca, numa passada só, cada mensagem achada no texto pelo nome da classe. */
    String replaceIn(String value) {
      if (pattern == null) {
        return value;
      }
      return pattern
          .matcher(value)
          .replaceAll(match -> Matcher.quoteReplacement(classByMessage.get(match.group())));
    }

    private static void add(
        Map<String, String> classByMessage, @Nullable String message, String className) {
      if (message != null && message.length() >= MIN_REPLACED_LENGTH && !message.isBlank()) {
        classByMessage.putIfAbsent(message, className);
      }
    }

    /**
     * A mais longa vem antes porque pode conter outra, como a mensagem {@code causa.toString()} de
     * uma exceção criada só com a causa.
     */
    private static @Nullable Pattern patternOf(Map<String, String> classByMessage) {
      if (classByMessage.isEmpty()) {
        return null;
      }
      return Pattern.compile(
          classByMessage.keySet().stream()
              .sorted(Comparator.comparingInt(String::length).reversed())
              .map(Pattern::quote)
              .collect(Collectors.joining("|")));
    }
  }
}
