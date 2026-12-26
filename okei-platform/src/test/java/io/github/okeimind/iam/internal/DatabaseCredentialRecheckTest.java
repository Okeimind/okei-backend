package io.github.okeimind.iam.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.okeimind.iam.AuthenticationResult.Refusal;
import io.github.okeimind.iam.GeneratedApiKey;
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.tenancy.TenantScope;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** A credencial lida de novo no banco, com os estados e a ordem da autenticação. */
class DatabaseCredentialRecheckTest {

  private static final Instant NOW = Instant.parse("2026-05-04T10:00:00.500Z");

  private final GeneratedApiKey generated = new SecureApiKeyGenerator().generate("production");
  private final UUID credential = UUID.randomUUID();
  private final UUID organization = UUID.randomUUID();
  private final UUID account = UUID.randomUUID();
  private final MutableClock clock = new MutableClock(NOW, ZoneOffset.UTC);
  private final CredentialResolver resolver = mock(CredentialResolver.class);
  private final DatabaseCredentialRecheck recheck = new DatabaseCredentialRecheck(resolver, clock);
  private final RequestActor actor =
      new RequestActor(
          credential,
          TenantScope.account("production", organization, account),
          null,
          Set.of("credentials:manage"),
          null,
          generated.keyId());

  @BeforeEach
  void openTransaction() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
  }

  @AfterEach
  void closeTransaction() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  private void stored(
      UUID id,
      @Nullable Instant expiresAt,
      @Nullable String accountStatus,
      String organizationStatus) {
    when(resolver.resolve(generated.keyId()))
        .thenReturn(
            Optional.of(
                new ResolvedCredential(
                    id,
                    organization,
                    accountStatus == null ? null : account,
                    "production",
                    generated.secretHash(),
                    List.of("credentials:manage"),
                    expiresAt,
                    accountStatus,
                    organizationStatus)));
  }

  @Test
  void aCurrentCredentialPassesAndIsReadEachTime() {
    stored(credential, null, "active", "active");

    assertThat(recheck.recheck(actor)).isEmpty();
    assertThat(recheck.recheck(actor)).isEmpty();

    verify(resolver, times(2)).resolve(generated.keyId());
  }

  /** A função devolve vazio para a revogada e para a que não existe. */
  @Test
  void aRevokedCredentialIsUnauthorized() {
    when(resolver.resolve(generated.keyId())).thenReturn(Optional.empty());

    assertThat(recheck.recheck(actor)).contains(Refusal.UNAUTHENTICATED);
  }

  @Test
  void aRowOfAnotherCredentialIsUnauthorized() {
    stored(UUID.randomUUID(), null, "active", "active");

    assertThat(recheck.recheck(actor)).contains(Refusal.UNAUTHENTICATED);
  }

  @Test
  void theTermIsComparedWithTheClock() {
    stored(credential, NOW, "active", "active");
    assertThat(recheck.recheck(actor)).contains(Refusal.UNAUTHENTICATED);

    stored(credential, NOW.plusNanos(1_000), "active", "active");
    assertThat(recheck.recheck(actor)).isEmpty();
  }

  @Test
  void aDeactivatedOrganizationOrAccountIsForbidden() {
    stored(credential, null, "active", "deactivated");
    assertThat(recheck.recheck(actor)).contains(Refusal.FORBIDDEN);

    stored(credential, null, "deactivated", "active");
    assertThat(recheck.recheck(actor)).contains(Refusal.FORBIDDEN);

    stored(credential, null, null, "deactivated");
    assertThat(recheck.recheck(actor)).contains(Refusal.FORBIDDEN);
  }

  /** A mesma ordem da autenticação: o 401 vem antes do 403. */
  @Test
  void anExpiredCredentialOfADeactivatedOrganizationIsUnauthorized() {
    stored(credential, NOW, "active", "deactivated");

    assertThat(recheck.recheck(actor)).contains(Refusal.UNAUTHENTICATED);
  }

  @Test
  void outsideATransactionTheReadIsRefusedBeforeTheDatabase() {
    TransactionSynchronizationManager.setActualTransactionActive(false);

    assertThatIllegalStateException().isThrownBy(() -> recheck.recheck(actor));
    verify(resolver, never()).resolve(anyString());
  }
}
