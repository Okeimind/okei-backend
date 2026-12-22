package io.github.okeimind.audit.internal;

import io.github.okeimind.audit.AuditCatalog;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * O catálogo como o {@link JdbcAuditTrail} o consulta: se o tipo existe, se é automático e se os
 * campos combinam com o tipo. Na aplicação é sempre o {@link #STANDARD}, sobre o {@link
 * AuditCatalog}; a configuração automática só usa outro quando um bean deste tipo é declarado.
 */
public interface AuditEventCatalog {

  /** O catálogo da trilha. */
  AuditEventCatalog STANDARD =
      new AuditEventCatalog() {
        @Override
        public boolean known(String type) {
          return AuditCatalog.type(type).isPresent();
        }

        @Override
        public boolean automatic(String type) {
          return AuditCatalog.isAutomatic(type);
        }

        @Override
        public void check(String type, Map<String, ? extends @Nullable Object> data) {
          AuditCatalog.check(type, data);
        }

        @Override
        public String toString() {
          return "AuditEventCatalog.STANDARD";
        }
      };

  boolean known(String type);

  boolean automatic(String type);

  /**
   * Confere os campos contra o tipo.
   *
   * @throws io.github.okeimind.audit.AuditRejectedException com o motivo da recusa
   */
  void check(String type, Map<String, ? extends @Nullable Object> data);
}
