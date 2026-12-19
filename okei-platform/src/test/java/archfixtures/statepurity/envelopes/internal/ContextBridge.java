package archfixtures.statepurity.envelopes.internal;

import archfixtures.statepurity.tenancy.TenantContext;

public class ContextBridge {

  private final TenantContext tenants;

  public ContextBridge(TenantContext tenants) {
    this.tenants = tenants;
  }

  public void run(Runnable work) {
    tenants.run(work);
  }
}
