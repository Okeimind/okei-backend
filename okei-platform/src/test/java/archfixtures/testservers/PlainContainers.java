package archfixtures.testservers;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** Iscas: contêineres sem a nova tentativa quando a porta foi tomada. */
public class PlainContainers {

  Object created(DockerImageName image) {
    return new PostgreSQLContainer(image);
  }

  public static class Extended extends GenericContainer<Extended> {}
}
