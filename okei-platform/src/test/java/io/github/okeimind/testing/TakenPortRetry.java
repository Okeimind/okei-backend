package io.github.okeimind.testing;

import com.github.dockerjava.api.exception.DockerException;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Sobe o contêiner de novo, com outra porta, quando o Docker recusa a porta escolhida porque outro
 * programa a tomou. Qualquer outra falha de subida reprova na primeira vez.
 */
final class TakenPortRetry {

  static final int ATTEMPTS = 3;

  /**
   * Recusas do Docker por porta ocupada: por outro contêiner, por um programa do computador no
   * Docker Desktop e por um programa do computador no Linux.
   */
  private static final Pattern TAKEN =
      Pattern.compile(
          "port is already allocated"
              + "|ports are not available: .*address already in use"
              + "|failed to bind host port .*address already in use",
          Pattern.DOTALL);

  private static final Logger LOG = LoggerFactory.getLogger(TakenPortRetry.class);

  private TakenPortRetry() {}

  static void start(String image, Runnable start) {
    for (int attempt = 1; ; attempt++) {
      try {
        start.run();
        return;
      } catch (RuntimeException e) {
        if (!portTaken(e)) {
          throw e;
        }
        if (attempt == ATTEMPTS) {
          throw new ContainerStartupException(
              "container %s did not start: another program took its port on %s in %d attempts"
                  .formatted(image, LoopbackPorts.ADDRESS, ATTEMPTS),
              e);
        }
        LOG.warn(
            "event=test_container_port_taken image={} attempt={} of={}", image, attempt, ATTEMPTS);
      }
    }
  }

  /** Só a recusa do próprio Docker conta: o mesmo texto no log do contêiner é outra falha. */
  static boolean portTaken(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof DockerException && TAKEN.matcher(cause.getMessage()).find()) {
        return true;
      }
    }
    return false;
  }
}
