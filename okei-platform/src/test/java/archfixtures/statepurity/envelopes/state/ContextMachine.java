package archfixtures.statepurity.envelopes.state;

import archfixtures.statepurity.tenancy.TenantContext;

public class ContextMachine {

  public void apply(TenantContext tenants) {
    tenants.run(() -> {});
  }
}
