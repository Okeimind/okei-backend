package io.github.okeimind.ops.logging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Handler padrão de exceção não tratada: registra pelo SLF4J, com a exceção anexada, e o log JSON
 * sai sem a mensagem dela. Sem ele, a JVM escreve no stderr a classe e a mensagem da exceção, fora
 * do JSON e sem máscara.
 *
 * <p>{@link #install()} não substitui um handler padrão que outra biblioteca já tenha instalado.
 */
public final class UncaughtExceptionLogger implements Thread.UncaughtExceptionHandler {

  private static final Logger LOG = LoggerFactory.getLogger(UncaughtExceptionLogger.class);

  private UncaughtExceptionLogger() {}

  @Override
  public void uncaughtException(Thread thread, Throwable error) {
    LOG.error("Uncaught exception, thread terminated", error);
  }

  /**
   * Instala este handler como padrão da JVM quando não há nenhum. Se outro já estiver instalado,
   * ele fica, e o fato é registrado.
   *
   * @return {@code true} se este handler é o padrão depois da chamada
   */
  public static synchronized boolean install() {
    Thread.UncaughtExceptionHandler current = Thread.getDefaultUncaughtExceptionHandler();
    if (current instanceof UncaughtExceptionLogger) {
      return true;
    }
    if (current != null) {
      LOG.warn(
          "Default uncaught exception handler {} already installed and kept",
          current.getClass().getName());
      return false;
    }
    Thread.setDefaultUncaughtExceptionHandler(new UncaughtExceptionLogger());
    return true;
  }
}
