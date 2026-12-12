package io.github.okeimind.files;

/** Não há linha em {@code storage_location} para o par (ambiente, classe) pedido. */
public class StorageRouteNotFoundException extends StorageException {

  private final StorageEnvironment environment;
  private final DataClass dataClass;

  public StorageRouteNotFoundException(StorageEnvironment environment, DataClass dataClass) {
    super(
        "No storage route for environment "
            + environment.value()
            + " and data class "
            + dataClass.value());
    this.environment = environment;
    this.dataClass = dataClass;
  }

  public StorageEnvironment environment() {
    return environment;
  }

  public DataClass dataClass() {
    return dataClass;
  }
}
