package io.github.okeimind.idempotency;

import java.util.UUID;

/** Corpo da resposta de um método {@link Idempotent}: o recurso criado ou afetado. */
public interface IdempotentResource {

  /** Identificador do recurso, gravado no registro para a repetição o ler de novo. */
  UUID id();
}
