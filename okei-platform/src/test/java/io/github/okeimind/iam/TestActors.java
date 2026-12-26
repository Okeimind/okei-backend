package io.github.okeimind.iam;

import io.github.okeimind.tenancy.TenantScope;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Atores para os testes que não passam pela autenticação, com a parte pública da chave sorteada.
 */
public final class TestActors {

  private TestActors() {}

  /** Ator de uma credencial sem prazo. */
  public static RequestActor of(
      UUID credentialId, TenantScope scope, @Nullable UUID onBehalfOf, Set<String> apiScopes) {
    return expiring(credentialId, scope, onBehalfOf, apiScopes, null);
  }

  /** Ator de uma credencial com o prazo dado. */
  public static RequestActor expiring(
      UUID credentialId,
      TenantScope scope,
      @Nullable UUID onBehalfOf,
      Set<String> apiScopes,
      @Nullable Instant expiresAt) {
    String keyId = UUID.randomUUID().toString().replace("-", "");
    return new RequestActor(credentialId, scope, onBehalfOf, apiScopes, expiresAt, keyId);
  }
}
