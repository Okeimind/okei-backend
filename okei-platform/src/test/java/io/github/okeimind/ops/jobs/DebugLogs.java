package io.github.okeimind.ops.jobs;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.AppenderBase;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.LoggerFactory;

/**
 * Todos os eventos de log, com a mensagem, os argumentos e a exceção com as causas, sem passar pelo
 * encoder da aplicação, que mascara e tira mensagens de exceção. {@link #start()} liga {@code
 * DEBUG} na aplicação e no acesso do Spring ao banco; {@link #startWithEveryLogger()} liga {@code
 * TRACE} em todos os loggers.
 */
public final class DebugLogs implements AutoCloseable {

  private static final List<String> DATABASE_LOGGERS =
      List.of("io.github.okeimind", "org.springframework.jdbc", "org.springframework.transaction");

  private final List<String> events = new CopyOnWriteArrayList<>();
  private final List<Logger> loggers = new ArrayList<>();
  private final List<Level> levels = new ArrayList<>();
  private final Logger root;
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
    for (int index = 0; index < loggers.size(); index++) {
      loggers.get(index).setLevel(levels.get(index));
    }
  }
}
