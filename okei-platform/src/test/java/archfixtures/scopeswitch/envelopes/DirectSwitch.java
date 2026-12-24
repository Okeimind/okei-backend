package archfixtures.scopeswitch.envelopes;

import archfixtures.scopeswitch.tenancy.TenantContext;

/** Isca: módulo de negócio chama a troca de escopo direto. */
public class DirectSwitch {

  private final TenantContext tenants;

  public DirectSwitch(TenantContext tenants) {
    this.tenants = tenants;
  }

  public String run() {
    return tenants.switchScope("sandbox", () -> "both environments");
  }
}
