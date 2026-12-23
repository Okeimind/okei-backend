package io.github.okeimind.audit.internal;

import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * O catálogo como o {@link JdbcAuditTrail} o consulta: se o tipo existe, se é automático e se os
 * campos combinam com o tipo. Visível só neste pacote. Na aplicação é sempre o {@link
 * StandardEventCatalog}: a configuração automática não tem ponto de injeção para outro, e o {@code
 * ArchitectureTest} recusa outra implementação no código de produção.
 */
interface AuditEventCatalog {

  boolean known(String type);

  boolean automatic(String type);

  /**
   * Confere os campos contra o tipo.
   *
   * @throws io.github.okeimind.audit.AuditRejectedException com o motivo da recusa
   */
  void check(String type, Map<String, ? extends @Nullable Object> data);
}
