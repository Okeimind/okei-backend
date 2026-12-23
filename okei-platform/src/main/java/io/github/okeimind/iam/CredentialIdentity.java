package io.github.okeimind.iam;

import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A credencial cujo segredo já conferiu, antes das checagens de estado e de conta-alvo: o que o
 * limite por credencial precisa para escolher o balde. O {@link #toString()} não mostra
 * identificadores.
 *
 * @param credentialId a credencial
 * @param environment ambiente da credencial ({@code production} ou {@code sandbox})
 * @param organizationId organização da credencial
 * @param accountId conta da credencial de conta; nulo na credencial de organização
 */
public record CredentialIdentity(
    UUID credentialId, String environment, UUID organizationId, @Nullable UUID accountId) {

  public CredentialIdentity {
    Objects.requireNonNull(credentialId, "credentialId");
    Objects.requireNonNull(environment, "environment");
    Objects.requireNonNull(organizationId, "organizationId");
  }

  @Override
  public String toString() {
    return "CredentialIdentity[redacted]";
  }
}
