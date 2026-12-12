package io.github.okeimind.files.internal;

import io.github.okeimind.files.DataClass;
import io.github.okeimind.files.StorageEnvironment;
import java.util.Optional;

/** Busca da rota de uma combinação de ambiente e classe de dado. */
@FunctionalInterface
public interface StorageLocations {

  Optional<StorageLocation> find(StorageEnvironment environment, DataClass dataClass);
}
