package io.github.okeimind.audit;

import io.github.okeimind.audit.internal.AuditEventCatalog;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Catálogo dos testes da mecânica da cadeia e do verificador, que gravam payloads livres (números
 * lidos de volta do {@code jsonb}, aninhamento, campos de controle). Aceita qualquer tipo no
 * formato e qualquer campo; a regra do ator plataforma continua a do catálogo, e as conferências da
 * JCS, do caractere nulo e dos limites de leitura continuam no {@code append}. O catálogo real é
 * provado pelo {@code AuditPayloadTest} e pelo {@code AuditCatalogIT}.
 */
public final class FreePayloadCatalog implements AuditEventCatalog {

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
}
