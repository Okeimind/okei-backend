package io.github.okeimind.testing;

import java.util.List;
import org.testcontainers.containers.GenericContainer;

/**
 * Contêineres pausados enquanto o bloco dura. Os processos deles param sem fechar nada: a conexão
 * continua aberta e ninguém responde, como num banco travado. A porta publicada segue aceitando
 * conexão, e o servidor atrás dela não fala.
 */
public final class FrozenContainers implements AutoCloseable {

  private final List<GenericContainer<?>> containers;

  private FrozenContainers(List<GenericContainer<?>> containers) {
    this.containers = containers;
  }

  public static FrozenContainers freeze(GenericContainer<?>... containers) {
    FrozenContainers frozen = new FrozenContainers(List.of(containers));
    for (GenericContainer<?> container : containers) {
      container.getDockerClient().pauseContainerCmd(container.getContainerId()).exec();
    }
    return frozen;
  }

  @Override
  public void close() {
    for (GenericContainer<?> container : containers) {
      container.getDockerClient().unpauseContainerCmd(container.getContainerId()).exec();
    }
  }
}
