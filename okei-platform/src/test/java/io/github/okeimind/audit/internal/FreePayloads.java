package io.github.okeimind.audit.internal;

import io.github.okeimind.audit.AuditCatalog;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;

/**
 * Trilha com o catálogo livre, para os testes da mecânica da cadeia e do verificador, que gravam
 * payloads fora do catálogo de eventos (números lidos de volta do {@code jsonb}, aninhamento,
 * campos de controle). Aceita qualquer tipo no formato e qualquer campo; a regra do ator plataforma
 * continua a do catálogo, e a cópia, a JCS, o caractere nulo e os limites de leitura continuam no
 * {@code append}. Existe só nos fontes de teste: a aplicação não tem como usar outro catálogo.
 */
public final class FreePayloads {

  private FreePayloads() {}

  /** Catálogo que aceita todo tipo e todo campo. */
  static final AuditEventCatalog CATALOG =
      new AuditEventCatalog() {
        @Override
        public boolean known(String type) {
          return true;
        }

        @Override
        public boolean automatic(String type) {
          return AuditCatalog.isAutomatic(type);
        }

        @Override
        public void check(String type, Map<String, ? extends @Nullable Object> data) {}
      };

  /** Trilha sobre o escritor dado, com o catálogo livre. */
  public static JdbcAuditTrail trail(ChainWriter writer) {
    return new JdbcAuditTrail(writer, CATALOG);
  }

  /** Troca a trilha da configuração automática pela trilha com o catálogo livre. */
  public static BeanPostProcessor replacingTheTrail(ObjectProvider<ChainWriter> writer) {
    return new BeanPostProcessor() {
      @Override
      public Object postProcessAfterInitialization(Object bean, String name) {
        return bean instanceof JdbcAuditTrail ? trail(writer.getObject()) : bean;
      }
    };
  }
}
