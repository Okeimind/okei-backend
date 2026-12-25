package io.github.okeimind.sealing.signer;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** Guarda o que o processo escreve no log, com a exceção inteira quando houver. */
final class LogCapture extends Handler implements AutoCloseable {

  private final Logger logger = Logger.getLogger("");
  final List<String> lines = new CopyOnWriteArrayList<>();

  LogCapture() {
    logger.addHandler(this);
  }

  @Override
  public void publish(LogRecord entry) {
    StringWriter text = new StringWriter();
    text.append(entry.getMessage());
    if (entry.getParameters() != null) {
      text.append(List.of(entry.getParameters()).toString());
    }
    if (entry.getThrown() != null) {
      entry.getThrown().printStackTrace(new PrintWriter(text, true));
    }
    lines.add(text.toString());
  }

  /** Espera até uma linha com o trecho, com teto de 10 s. */
  void await(String fragment) throws InterruptedException {
    long end = System.nanoTime() + 10_000_000_000L;
    while (lines.stream().noneMatch(line -> line.contains(fragment))) {
      if (System.nanoTime() > end) {
        throw new AssertionError("no log line with " + fragment + " in " + lines);
      }
      Thread.sleep(10);
    }
  }

  @Override
  public void flush() {}

  @Override
  public void close() {
    logger.removeHandler(this);
  }
}
