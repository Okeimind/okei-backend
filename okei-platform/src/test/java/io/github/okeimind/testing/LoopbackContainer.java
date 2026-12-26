package io.github.okeimind.testing;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/** Contêiner de teste que tenta outra porta quando a escolhida foi tomada. */
public final class LoopbackContainer extends GenericContainer<LoopbackContainer> {

  public LoopbackContainer(DockerImageName image) {
    super(image);
  }

  @Override
  public void start() {
    TakenPortRetry.start(getDockerImageName(), super::start);
  }
}
