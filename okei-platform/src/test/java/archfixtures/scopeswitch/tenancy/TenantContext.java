package archfixtures.scopeswitch.tenancy;

import java.util.function.Supplier;

public interface TenantContext {

  <T> T call(String scope, Supplier<T> work);

  <T> T switchScope(String scope, Supplier<T> work);
}
