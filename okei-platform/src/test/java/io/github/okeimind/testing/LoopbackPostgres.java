package io.github.okeimind.testing;

import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** PostgreSQL de teste que tenta outra porta quando a escolhida foi tomada. */
public final class LoopbackPostgres extends PostgreSQLContainer {

  public LoopbackPostgres(DockerImageName image) {
    super(image);
  }

  @Override
  public void start() {
    TakenPortRetry.start(getDockerImageName(), super::start);
  }
}
