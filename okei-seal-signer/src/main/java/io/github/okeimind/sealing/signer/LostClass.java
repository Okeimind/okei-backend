package io.github.okeimind.sealing.signer;

import java.util.Optional;

/**
 * Uma classe que a JVM não conseguiu carregar. Ela não tenta de novo, então o processo não se
 * recupera sozinho, e a falha não pode virar uma recusa comum. O erro pode vir dentro de outra
 * exceção, como a do provedor de criptografia.
 */
final class LostClass {

  private static final int MAX_CAUSES = 16;

  private LostClass() {}

  static Optional<LinkageError> in(Throwable e) {
    Throwable cause = e;
    for (int depth = 0; cause != null && depth < MAX_CAUSES; depth++) {
      if (cause instanceof LinkageError error) {
        return Optional.of(error);
      }
      cause = cause.getCause();
    }
    return Optional.empty();
  }

  /** Lança o erro da carga, se houver um na exceção. */
  static void rethrow(Throwable e) {
    Optional<LinkageError> error = in(e);
    if (error.isPresent()) {
      throw error.get();
    }
  }
}
