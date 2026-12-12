package io.github.okeimind.spikes.s2.trail;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Conta dona de um escopo da trilha, com a organização e o ambiente. */
public record TenantRef(UUID organizationId, UUID accountId, String environment) {

  private static final Set<String> ENVIRONMENTS = Set.of("production", "sandbox");

  public TenantRef {
    Objects.requireNonNull(organizationId, "organizationId");
    Objects.requireNonNull(accountId, "accountId");
    if (!ENVIRONMENTS.contains(environment)) {
      throw new IllegalArgumentException("environment must be production or sandbox");
    }
  }

  public static TenantRef production(UUID organizationId, UUID accountId) {
    return new TenantRef(organizationId, accountId, "production");
  }
}
