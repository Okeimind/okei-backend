package io.github.okeimind.sealing.signer;

import java.util.logging.LogManager;

/**
 * Segura as saídas do {@code java.util.logging} até o fim da parada.
 *
 * <p>O {@link LogManager} do JDK registra um gancho de encerramento que fecha todas as saídas, e a
 * JVM roda os ganchos ao mesmo tempo. Sem esta classe, as linhas escritas durante a parada do
 * processo se perdem.
 */
public final class SignerLogManager extends LogManager {

  private volatile boolean held;

  /** A partir daqui, o gancho do JDK não fecha as saídas. */
  static void hold() {
    if (LogManager.getLogManager() instanceof SignerLogManager manager) {
      manager.held = true;
    }
  }

  /** Fecha as saídas, no fim da parada. */
  static void release() {
    if (LogManager.getLogManager() instanceof SignerLogManager manager) {
      manager.held = false;
      manager.reset();
    }
  }

  @Override
  public void reset() {
    if (!held) {
      super.reset();
    }
  }
}
