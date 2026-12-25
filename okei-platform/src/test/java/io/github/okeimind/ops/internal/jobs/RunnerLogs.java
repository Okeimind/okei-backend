package io.github.okeimind.ops.internal.jobs;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.AppenderBase;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.LoggerFactory;

/** O que o laço e a devolução registram, com a exceção inteira se houver, sem subir a aplicação. */
public final class RunnerLogs implements AutoCloseable {

  private final Logger logger = (Logger) LoggerFactory.getLogger(JobRunner.class.getPackageName());
  private final Level previous = logger.getLevel();
  private final List<String> lines = new CopyOnWriteArrayList<>();
  private final AppenderBase<ILoggingEvent> appender =
      new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
          lines.add(
              event.getFormattedMessage()
                  + (event.getThrowableProxy() == null
                      ? ""
                      : "\n" + ThrowableProxyUtil.asString(event.getThrowableProxy())));
        }
      };

  private RunnerLogs() {}

  public static RunnerLogs start() {
    RunnerLogs logs = new RunnerLogs();
    logs.appender.setContext(logs.logger.getLoggerContext());
    logs.appender.start();
    logs.logger.setLevel(Level.DEBUG);
    logs.logger.addAppender(logs.appender);
    return logs;
  }

  public List<String> lines() {
    return List.copyOf(lines);
  }

  @Override
  public void close() {
    logger.detachAppender(appender);
    logger.setLevel(previous);
    appender.stop();
  }
}
