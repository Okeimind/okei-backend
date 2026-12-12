package io.github.okeimind.ops;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Tenant dono de um job: a conta, a organização da conta e o ambiente. O job roda sempre no escopo
 * {@code account} desta conta.
 */
public record JobTenant(UUID organizationId, UUID accountId, String environment) {

  private static final Set<String> ENVIRONMENTS = Set.of("production", "sandbox");

  public JobTenant {
    Objects.requireNonNull(organizationId, "organizationId");
    Objects.requireNonNull(accountId, "accountId");
    Objects.requireNonNull(environment, "environment");
    if (!ENVIRONMENTS.contains(environment)) {
      throw new IllegalArgumentException("environment must be production or sandbox");
    }
  }
}
