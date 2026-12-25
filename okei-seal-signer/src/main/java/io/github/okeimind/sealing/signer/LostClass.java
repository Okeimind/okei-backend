package io.github.okeimind.sealing.signer;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Uma classe que a JVM não conseguiu carregar. Ela não tenta de novo, então o processo não se
 * recupera sozinho, e a falha não pode virar uma recusa comum. O erro pode vir dentro de outra
 * exceção: como causa, na do provedor de criptografia, ou suprimido, quando o fechamento do socket
 * falha depois de outro erro.
 */
final class LostClass {

  private static final int MAX_VISITED = 64;

  private LostClass() {}

  static Optional<LinkageError> in(Throwable e) {
    Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
    Deque<Throwable> pending = new ArrayDeque<>(List.of(e));
    while (!pending.isEmpty() && visited.size() < MAX_VISITED) {
      Throwable current = pending.remove();
      if (current instanceof LinkageError error) {
        return Optional.of(error);
      }
      if (visited.add(current)) {
        if (current.getCause() != null) {
          pending.add(current.getCause());
        }
        pending.addAll(List.of(current.getSuppressed()));
      }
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
