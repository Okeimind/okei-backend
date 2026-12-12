package io.github.okeimind.files;

import org.jspecify.annotations.Nullable;

/** Falha da porta de storage: rota ausente, objeto ausente ou erro do provedor. */
public class StorageException extends RuntimeException {

  public StorageException(String message) {
    super(message);
  }

  public StorageException(String message, @Nullable Throwable cause) {
    super(message, cause);
  }
}
