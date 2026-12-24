package archfixtures.scopeswitch.webhooks;

import archfixtures.scopeswitch.tenancy.TenantContext;
import java.util.function.Function;

/** Isca: a troca de escopo fica dentro de uma lambda guardada num campo. */
public class LambdaSwitch {

  private final Function<TenantContext, String> work =
      tenants -> tenants.switchScope("sandbox", () -> "inside a lambda");

  public String run(TenantContext tenants) {
    return work.apply(tenants);
  }
}
