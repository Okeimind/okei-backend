package archfixtures.scopeswitch.envelopes.internal;

import archfixtures.scopeswitch.tenancy.TenantContext;

/** Isca do segundo salto: a classe chamada pelo serviço é a que troca de escopo. */
public class SwitchHelper {

  private final TenantContext tenants;

  public SwitchHelper(TenantContext tenants) {
    this.tenants = tenants;
  }

  public String other() {
    return tenants.switchScope("sandbox", () -> "other");
  }
}
