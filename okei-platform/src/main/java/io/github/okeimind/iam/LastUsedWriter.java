package io.github.okeimind.iam;

import io.github.okeimind.tenancy.TenantScope;
import java.time.Instant;
import java.util.UUID;

/** Grava o último uso de uma credencial de API. */
public interface LastUsedWriter {

  /**
   * Avança o último uso até o instante, numa transação própria. Um instante anterior ao gravado não
   * muda nada. A chamada não espera pela linha: se outra transação a segura, ela falha, e quem
   * chamou tenta de novo depois.
   *
   * @param credentialScope escopo da própria credencial: {@code account} para a de conta e {@code
   *     org} para a de organização, também quando ela agiu numa conta
   * @return {@code false} se o escopo não enxerga a credencial
   */
  boolean write(TenantScope credentialScope, UUID credentialId, Instant lastUsed);
}
