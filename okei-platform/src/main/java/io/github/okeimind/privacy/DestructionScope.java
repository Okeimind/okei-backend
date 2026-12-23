package io.github.okeimind.privacy;

import java.util.Objects;
import java.util.UUID;

/**
 * Signatário dono de um {@code key_ref}, o escopo da trilha em que a destruição é registrada e o
 * tenant desse escopo (organização e conta do envelope), resolvidos pelo {@link
 * DestructionScopeResolver}. A destruição abre a transação do passo 2 no contexto de tenant da
 * conta, para quem grava no gancho entrar nela.
 */
public record DestructionScope(
    UUID signerId,
    KeyEnvironment environment,
    String trailScopeType,
    UUID trailScopeId,
    UUID organizationId,
    UUID accountId) {

  public DestructionScope {
    Objects.requireNonNull(signerId, "signerId");
    Objects.requireNonNull(environment, "environment");
    Objects.requireNonNull(trailScopeType, "trailScopeType");
    Objects.requireNonNull(trailScopeId, "trailScopeId");
    Objects.requireNonNull(organizationId, "organizationId");
    Objects.requireNonNull(accountId, "accountId");
  }
}
