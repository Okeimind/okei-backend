package io.github.okeimind.db;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.AppenderBase;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.LoggerFactory;

/**
 * Appender em memória no logger raiz que guarda, de cada evento, a mensagem formatada e o texto
 * inteiro da exceção anexada, com causas e pilha. É mais do que o log JSON da aplicação grava, e
 * serve aos testes de banco que rodam sem a configuração de log do Spring.
 */
final class RawLogCapture implements AutoCloseable {

  private final Logger root;
  private final List<String> lines = new ArrayList<>();
  private final AppenderBase<ILoggingEvent> appender =
      new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
          String text =
              event.getFormattedMessage()
                  + (event.getThrowableProxy() == null
                      ? ""
                      : "\n" + ThrowableProxyUtil.asString(event.getThrowableProxy()));
          synchronized (lines) {
            lines.add(text);
          }
        }
      };

  private RawLogCapture(Logger root) {
    this.root = root;
  }

  static RawLogCapture start() {
    LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
    Logger root = context.getLogger(Logger.ROOT_LOGGER_NAME);
    RawLogCapture capture = new RawLogCapture(root);
    capture.appender.setContext(context);
    capture.appender.setName("RAW_CAPTURE");
    capture.appender.start();
    root.addAppender(capture.appender);
    return capture;
  }

  List<String> lines() {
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
