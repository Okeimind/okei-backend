package archfixtures.boundary.audit;

import io.github.okeimind.tenancy.TenantScoped;

/** Isca: repositório no pacote público de {@code audit}, fora de {@code internal}. */
public class AuditRecordRepository implements TenantScoped {

  public void save(String event) {}
}
