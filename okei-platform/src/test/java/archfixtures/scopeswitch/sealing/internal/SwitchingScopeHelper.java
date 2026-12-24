package archfixtures.scopeswitch.sealing.internal;

import archfixtures.scopeswitch.sealing.ScopeHelper;
import archfixtures.scopeswitch.tenancy.TenantContext;

/** Implementação da interface injetada, que troca de escopo. */
public class SwitchingScopeHelper implements ScopeHelper {

  private final TenantContext tenants;

  public SwitchingScopeHelper(TenantContext tenants) {
    this.tenants = tenants;
  }

  @Override
  public String inBothEnvironments() {
    return tenants.switchScope("sandbox", () -> "injected");
  }
}
