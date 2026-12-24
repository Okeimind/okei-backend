package archfixtures.scopeswitch.envelopes;

import archfixtures.scopeswitch.tenancy.TenantContext;

/** Cumpre a regra: um escopo por transação. */
public class SingleScope {

  private final TenantContext tenants;

  public SingleScope(TenantContext tenants) {
    this.tenants = tenants;
  }

  public String run() {
    return tenants.call("production", () -> "one scope");
  }
}
