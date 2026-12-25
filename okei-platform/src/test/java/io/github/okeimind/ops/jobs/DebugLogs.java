package io.github.okeimind.ops.jobs;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.AppenderBase;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jspecify.annotations.Nullable;
import org.slf4j.LoggerFactory;
import org.slf4j.bridge.SLF4JBridgeHandler;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/**
 * Todos os eventos de log, com a mensagem, os argumentos e a exceção com as causas, sem passar pelo
 * encoder da aplicação, que mascara e tira mensagens de exceção. {@link #start()} liga {@code
 * DEBUG} na aplicação e no acesso do Spring ao banco; {@link #startWithEveryLogger()} liga {@code
 * TRACE} em todos os loggers.
 *
 * <p>O driver do banco e o cliente SMTP escrevem pelo {@code java.util.logging}. A aplicação leva
 * esses eventos ao Logback na subida; no teste que não a sobe, quem faz isso é {@link
 * #startWithTheLevelsOfTheApplication()}.
 */
public final class DebugLogs implements AutoCloseable {

  private static final List<String> DATABASE_LOGGERS =
      List.of("io.github.okeimind", "org.springframework.jdbc", "org.springframework.transaction");

  private static final String LEVELS = "logging.level.";

  private static final java.util.logging.Logger JAVA_UTIL_ROOT =
      java.util.logging.Logger.getLogger("");

  private final List<String> events = new CopyOnWriteArrayList<>();
  private final List<Logger> loggers = new ArrayList<>();
  private final List<Level> levels = new ArrayList<>();
  private final Logger root;
  private java.util.logging.@Nullable Level javaUtilLevel;
  private boolean bridged;
  private final AppenderBase<ILoggingEvent> appender =
      new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
          StringBuilder text = new StringBuilder(event.getFormattedMessage());
          text.append(' ').append(event.getMDCPropertyMap());
          text.append(' ').append(Arrays.toString(event.getArgumentArray()));
          if (event.getThrowableProxy() != null) {
            text.append(' ').append(ThrowableProxyUtil.asString(event.getThrowableProxy()));
          }
          events.add(text.toString());
        }
      };

  private DebugLogs(LoggerContext context) {
    root = context.getLogger(Logger.ROOT_LOGGER_NAME);
    appender.setContext(context);
    appender.start();
    root.addAppender(appender);
  }

  public static DebugLogs start() {
    LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
    DebugLogs logs = new DebugLogs(context);
    DATABASE_LOGGERS.forEach(name -> logs.set(context.getLogger(name), Level.DEBUG));
    return logs;
  }

  public static DebugLogs startWithEveryLogger() {
    LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
    DebugLogs logs = new DebugLogs(context);
    for (Logger logger : context.getLoggerList()) {
      if (logger == logs.root || logger.getLevel() != null) {
        logs.set(logger, Level.TRACE);
      }
    }
    return logs;
  }

  /**
   * Liga {@code TRACE} só na raiz, como faz quem baixa o nível geral para investigar um problema.
   * Os loggers com nível próprio na configuração da aplicação ficam como estão.
   */
  public static DebugLogs startWithTheRootAtTrace() {
    LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
    DebugLogs logs = new DebugLogs(context);
    logs.set(logs.root, Level.TRACE);
    return logs;
  }

  /**
   * O mesmo que {@link #startWithTheRootAtTrace()} com a aplicação no ar: aplica os níveis do
   * {@code application.yml} e recebe o que sai pelo {@code java.util.logging}.
   */
  public static DebugLogs startWithTheLevelsOfTheApplication() {
    LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
    DebugLogs logs = new DebugLogs(context);
    logs.receiveJavaUtilLogging();
    logs.set(logs.root, Level.TRACE);
    for (PropertySource<?> source : applicationYaml()) {
      for (String name : ((EnumerablePropertySource<?>) source).getPropertyNames()) {
        if (name.startsWith(LEVELS)) {
          logs.set(
              context.getLogger(name.substring(LEVELS.length())),
              Level.valueOf(String.valueOf(source.getProperty(name))));
        }
      }
    }
    return logs;
  }

  /** Baixa para {@code TRACE} um logger que a configuração da aplicação segura. */
  public void lower(String logger) {
    set(((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger(logger), Level.TRACE);
  }

  private static List<PropertySource<?>> applicationYaml() {
    try {
      return new YamlPropertySourceLoader()
          .load("application", new ClassPathResource("application.yml"));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private void receiveJavaUtilLogging() {
    javaUtilLevel = JAVA_UTIL_ROOT.getLevel();
    if (!SLF4JBridgeHandler.isInstalled()) {
      SLF4JBridgeHandler.install();
      bridged = true;
    }
    // Quem decide o que passa é o nível do Logback.
    JAVA_UTIL_ROOT.setLevel(java.util.logging.Level.ALL);
  }

  private void set(Logger logger, Level level) {
    loggers.add(logger);
    levels.add(logger.getLevel());
    logger.setLevel(level);
  }

  public List<String> events() {
    return List.copyOf(events);
  }

  @Override
  public void close() {
    root.detachAppender(appender);
    appender.stop();
    // Do último para o primeiro: o logger mexido duas vezes volta ao nível de antes da captura.
    for (int index = loggers.size() - 1; index >= 0; index--) {
      loggers.get(index).setLevel(levels.get(index));
    }
    if (javaUtilLevel != null) {
      JAVA_UTIL_ROOT.setLevel(javaUtilLevel);
    }
    if (bridged) {
      SLF4JBridgeHandler.uninstall();
    }
  }
}
