package io.github.okeimind.iam.internal;

import io.github.okeimind.iam.SecretHash;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Linha devolvida pela função {@code resolve_credential}: identificação do tenant, hash do segredo,
 * escopos, expiração e os estados da conta e da organização. É o que o cache guarda.
 *
 * <p>O {@link #toString()} não mostra nada da linha.
 *
 * @param accountId nulo na credencial da organização
 * @param accountStatus nulo na credencial da organização
 */
record ResolvedCredential(
    UUID id,
    UUID organizationId,
    @Nullable UUID accountId,
    String environment,
    SecretHash secretHash,
    List<String> scopes,
    @Nullable Instant expiresAt,
    @Nullable String accountStatus,
    String organizationStatus) {

  static final String ACTIVE = "active";

  ResolvedCredential {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(organizationId, "organizationId");
    Objects.requireNonNull(environment, "environment");
    Objects.requireNonNull(secretHash, "secretHash");
    scopes = List.copyOf(scopes);
    Objects.requireNonNull(organizationStatus, "organizationStatus");
  }

  /** Se o prazo acabou no instante dado. No próprio instante do prazo, já acabou. */
  boolean expiredAt(Instant now) {
    return expiresAt != null && !now.isBefore(expiresAt);
  }

  /** Se a organização ou a conta da credencial está desativada. */
  boolean deactivated() {
    return !ACTIVE.equals(organizationStatus) || accountId != null && !ACTIVE.equals(accountStatus);
  }

  @Override
  public String toString() {
    return "ResolvedCredential[redacted]";
  }
}
