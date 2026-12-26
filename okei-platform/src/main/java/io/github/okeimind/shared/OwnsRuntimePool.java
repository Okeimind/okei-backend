package io.github.okeimind.shared;

import java.util.Optional;

/**
 * Bean que guarda um pool do PostgreSQL que não é o {@code DataSource} do contexto. Por esta
 * interface, a conferência dos prazos na subida o encontra.
 */
public interface OwnsRuntimePool {

  /** Vazio quando o processo não tem o banco deste pool. */
  Optional<RuntimePool> runtimePool();
}
