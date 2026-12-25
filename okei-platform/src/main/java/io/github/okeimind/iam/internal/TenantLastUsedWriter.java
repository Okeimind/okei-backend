package io.github.okeimind.iam.internal;

import io.github.okeimind.iam.LastUsedWriter;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionDefinition;

/** {@link LastUsedWriter} numa transação nova, no escopo da credencial. */
final class TenantLastUsedWriter implements LastUsedWriter {

  private static final TransactionDefinition OWN =
      new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

  private final TenantContext tenants;
  private final LastUsedRepository repository;

  TenantLastUsedWriter(TenantContext tenants, LastUsedRepository repository) {
    this.tenants = Objects.requireNonNull(tenants, "tenants");
    this.repository = Objects.requireNonNull(repository, "repository");
  }

  @Override
  public boolean write(TenantScope credentialScope, UUID credentialId, Instant lastUsed) {
    return tenants.call(
        credentialScope, OWN, transaction -> repository.advance(credentialId, lastUsed) > 0);
  }
}
