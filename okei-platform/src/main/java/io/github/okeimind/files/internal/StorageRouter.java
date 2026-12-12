package io.github.okeimind.files.internal;

import io.github.okeimind.files.DataClass;
import io.github.okeimind.files.StorageEnvironment;
import io.github.okeimind.files.StorageRouteNotFoundException;
import java.util.Objects;

/**
 * Escolhe a rota de storage pelo par (ambiente, classe). A rota é lida a cada operação, então uma
 * linha nova ou alterada vale sem reiniciar a aplicação. Sem rota, lança {@link
 * StorageRouteNotFoundException}: não há bucket padrão.
 */
public class StorageRouter {

  private final StorageLocations locations;

  public StorageRouter(StorageLocations locations) {
    this.locations = Objects.requireNonNull(locations, "locations");
  }

  public StorageLocation route(StorageEnvironment environment, DataClass dataClass) {
    Objects.requireNonNull(environment, "environment");
    Objects.requireNonNull(dataClass, "dataClass");
    return locations
        .find(environment, dataClass)
        .orElseThrow(() -> new StorageRouteNotFoundException(environment, dataClass));
  }
}
