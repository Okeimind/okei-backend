package io.github.okeimind.audit.internal;

import io.github.okeimind.audit.AuditCatalog;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** O catálogo da trilha, sobre o {@link AuditCatalog}. Única implementação de produção. */
final class StandardEventCatalog implements AuditEventCatalog {

  static final StandardEventCatalog INSTANCE = new StandardEventCatalog();

  private StandardEventCatalog() {}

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
    return "StandardEventCatalog";
  }
}
