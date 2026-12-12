package io.github.okeimind.ops;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.AppenderBase;
import ch.qos.logback.core.OutputStreamAppender;
import ch.qos.logback.core.encoder.Encoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.LoggerFactory;

/**
 * Appender em memória anexado ao logger raiz. Codifica cada evento com o mesmo encoder do appender
 * {@code CONSOLE} do {@code logback-spring.xml} e guarda as linhas, que são exatamente o que iria
 * para a saída padrão.
 */
public final class CapturedLogs implements AutoCloseable {

  private final Logger root;
  private final Encoder<ILoggingEvent> consoleEncoder;
  private final List<String> lines = new ArrayList<>();
  private final AppenderBase<ILoggingEvent> appender =
      new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
          String line = new String(consoleEncoder.encode(event), StandardCharsets.UTF_8);
          synchronized (lines) {
            lines.add(line);
          }
        }
      };

  private CapturedLogs(Logger root, Encoder<ILoggingEvent> consoleEncoder) {
    this.root = root;
    this.consoleEncoder = consoleEncoder;
  }

  public static CapturedLogs start() {
    LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
    Logger root = context.getLogger(Logger.ROOT_LOGGER_NAME);
    Encoder<ILoggingEvent> encoder = consoleEncoder(root.getAppender("CONSOLE"));
    CapturedLogs captured = new CapturedLogs(root, encoder);
    captured.appender.setContext(context);
    captured.appender.setName("CAPTURED");
    captured.appender.start();
    root.addAppender(captured.appender);
    return captured;
  }

  static Encoder<ILoggingEvent> consoleEncoder(Appender<ILoggingEvent> console) {
    if (console instanceof OutputStreamAppender<ILoggingEvent> stream) {
      return stream.getEncoder();
    }
    throw new IllegalStateException("CONSOLE appender not found on the root logger");
  }

  public List<String> lines() {
    synchronized (lines) {
      return List.copyOf(lines);
    }
  }

  @Override
  public void close() {
    root.detachAppender(appender);
    appender.stop();
  }
}
