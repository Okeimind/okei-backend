package io.github.okeimind.iam.internal;

import io.github.okeimind.iam.AuthenticationResult.Refusal;
import io.github.okeimind.iam.CredentialRecheck;
import io.github.okeimind.iam.RequestActor;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * {@link CredentialRecheck} pela {@code resolve_credential}, com as mesmas regras de estado e a
 * mesma ordem da autenticação. O segredo já foi comparado nesta requisição e não é comparado de
 * novo.
 */
final class DatabaseCredentialRecheck implements CredentialRecheck {

  private final CredentialResolver resolver;
  private final Clock clock;

  DatabaseCredentialRecheck(CredentialResolver resolver, Clock clock) {
    this.resolver = Objects.requireNonNull(resolver, "resolver");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  @Override
  public Optional<Refusal> recheck(RequestActor actor) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("the credential is read again inside the write transaction");
    }
    Optional<ResolvedCredential> current = resolver.resolve(actor.keyId());
    if (current.isEmpty()
        || !current.get().id().equals(actor.credentialId())
        || current.get().expiredAt(clock.instant())) {
      return Optional.of(Refusal.UNAUTHENTICATED);
    }
    return current.get().deactivated() ? Optional.of(Refusal.FORBIDDEN) : Optional.empty();
  }
}
