package archfixtures.scopeswitch.ops.cli;

import archfixtures.scopeswitch.tenancy.TenantContext;

/** Cumpre a regra: a ferramenta de operação troca de escopo. */
public class StatusCommand {

  private final TenantContext tenants;

  public StatusCommand(TenantContext tenants) {
    this.tenants = tenants;
  }

  public String run() {
    return tenants.call("production", () -> tenants.switchScope("sandbox", () -> "done"));
  }
}
