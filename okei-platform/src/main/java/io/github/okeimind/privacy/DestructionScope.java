package io.github.okeimind.privacy;

import java.util.Objects;
import java.util.UUID;

/**
 * Signatário dono de um {@code key_ref} e o escopo da trilha em que a destruição é registrada,
 * resolvidos pelo {@link DestructionScopeResolver}.
 */
public record DestructionScope(
    UUID signerId, KeyEnvironment environment, String trailScopeType, UUID trailScopeId) {

  public DestructionScope {
    Objects.requireNonNull(signerId, "signerId");
    Objects.requireNonNull(environment, "environment");
    Objects.requireNonNull(trailScopeType, "trailScopeType");
    Objects.requireNonNull(trailScopeId, "trailScopeId");
  }
}
