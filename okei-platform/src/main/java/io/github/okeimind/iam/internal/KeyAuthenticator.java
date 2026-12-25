package io.github.okeimind.iam.internal;

import io.github.okeimind.iam.ApiKeyAuthenticator;
import io.github.okeimind.iam.AuthenticationResult;
import io.github.okeimind.iam.AuthenticationResult.Authenticated;
import io.github.okeimind.iam.AuthenticationResult.Refusal;
import io.github.okeimind.iam.CredentialCheckpoint;
import io.github.okeimind.iam.CredentialIdentity;
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionDefinition;

/**
 * {@link ApiKeyAuthenticator} sobre o analisador, o cache, a {@code resolve_credential} e o
 * comparador único.
 *
 * <p>A conta-alvo da credencial de organização é conferida numa leitura de {@code account} no
 * escopo {@code org} da credencial, numa transação própria do {@code TenantContext}, só de leitura.
 * Só depois o ator recebe o escopo {@code account} da conta-alvo, que o serviço abre numa segunda
 * chamada ao {@code TenantContext}; o escopo {@code org} nunca vale para a conta-alvo com filtro na
 * aplicação.
 *
 * <p>A requisição autenticada é anotada em {@link CredentialUses}, em memória; a autenticação não
 * grava nada no banco.
 */
public final class KeyAuthenticator implements ApiKeyAuthenticator {

  /** Forma canônica do UUID: a conta-alvo fora dela é tratada como inexistente. */
  private static final Pattern UUID_TEXT =
      Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

  private static final TransactionDefinition READ_ONLY = readOnly();

  /**
   * Escopos de API que só valem no escopo {@code org}. O banco já recusa {@code accounts:manage} em
   * credencial de conta; se uma linha assim existir, o escopo não chega ao ator, nem ao da
   * credencial de organização que age numa conta-alvo.
   */
  static final Set<String> ORGANIZATION_ONLY_SCOPES = Set.of("accounts:manage");

  private final CredentialCache cache;
  private final CredentialResolver resolver;
  private final SecretComparator comparator;
  private final TargetAccountRepository targetAccounts;
  private final TenantContext tenants;
  private final Clock clock;
  private final CredentialUses uses;

  KeyAuthenticator(
      CredentialCache cache,
      CredentialResolver resolver,
      SecretComparator comparator,
      TargetAccountRepository targetAccounts,
      TenantContext tenants,
      Clock clock,
      CredentialUses uses) {
    this.cache = Objects.requireNonNull(cache, "cache");
    this.resolver = Objects.requireNonNull(resolver, "resolver");
    this.comparator = Objects.requireNonNull(comparator, "comparator");
    this.targetAccounts = Objects.requireNonNull(targetAccounts, "targetAccounts");
    this.tenants = Objects.requireNonNull(tenants, "tenants");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.uses = Objects.requireNonNull(uses, "uses");
  }

  @Override
  public AuthenticationResult authenticate(
      List<@Nullable String> authorizationValues, @Nullable String targetAccount) {
    return authenticate(authorizationValues, targetAccount, CredentialCheckpoint.ADMIT_ALL);
  }

  @Override
  public AuthenticationResult authenticate(
      List<@Nullable String> authorizationValues,
      @Nullable String targetAccount,
      CredentialCheckpoint checkpoint) {
    AuthenticationResult result = resolve(authorizationValues, targetAccount, checkpoint);
    if (result instanceof Authenticated authenticated) {
      uses.authenticated(authenticated.actor(), clock.instant());
    }
    return result;
  }

  private AuthenticationResult resolve(
      List<@Nullable String> authorizationValues,
      @Nullable String targetAccount,
      CredentialCheckpoint checkpoint) {
    Optional<PresentedKey> parsed = ApiKeyParser.parse(authorizationValues);
    if (parsed.isEmpty()) {
      checkpoint.failed(null);
      return Refusal.UNAUTHENTICATED;
    }
    PresentedKey presented = parsed.get();
    Optional<ResolvedCredential> resolved = cache.get(presented.keyId(), resolver::resolve);
    boolean matches =
        comparator.matches(
            presented.secretHash(), resolved.map(ResolvedCredential::secretHash).orElse(null));
    if (!matches || resolved.isEmpty()) {
      checkpoint.failed(presented.keyId());
      return Refusal.UNAUTHENTICATED;
    }
    ResolvedCredential credential = resolved.get();
    if (!credential.environment().equals(presented.environment())
        || isExpired(credential.expiresAt())) {
      checkpoint.failed(presented.keyId());
      return Refusal.UNAUTHENTICATED;
    }
    CredentialIdentity identity =
        new CredentialIdentity(
            credential.id(),
            credential.environment(),
            credential.organizationId(),
            credential.accountId());
    if (!checkpoint.admit(identity)) {
      return Refusal.LIMITED;
    }
    if (!ResolvedCredential.ACTIVE.equals(credential.organizationStatus())) {
      return Refusal.FORBIDDEN;
    }
    UUID ownAccount = credential.accountId();
    if (ownAccount != null && !ResolvedCredential.ACTIVE.equals(credential.accountStatus())) {
      return Refusal.FORBIDDEN;
    }
    if (targetAccount == null) {
      return new Authenticated(actor(credential, presented, ownScope(credential), null));
    }
    Optional<UUID> target = parseAccount(targetAccount);
    if (target.isEmpty()) {
      return Refusal.NOT_FOUND;
    }
    if (ownAccount != null) {
      return ownAccount.equals(target.get())
          ? new Authenticated(actor(credential, presented, ownScope(credential), null))
          : Refusal.NOT_FOUND;
    }
    return actingFor(credential, presented, target.get());
  }

  /** Confere a conta-alvo no escopo {@code org} e, se ela vale, declara o escopo dela. */
  private AuthenticationResult actingFor(
      ResolvedCredential credential, PresentedKey presented, UUID target) {
    TenantScope org = TenantScope.org(credential.environment(), credential.organizationId());
    Optional<String> status =
        tenants.call(org, READ_ONLY, transaction -> targetAccounts.statusOf(target));
    if (status == null || status.isEmpty()) {
      return Refusal.NOT_FOUND;
    }
    if (!ResolvedCredential.ACTIVE.equals(status.get())) {
      return Refusal.FORBIDDEN;
    }
    TenantScope account =
        TenantScope.account(credential.environment(), credential.organizationId(), target);
    return new Authenticated(actor(credential, presented, account, target));
  }

  private boolean isExpired(@Nullable Instant expiresAt) {
    return expiresAt != null && !clock.instant().isBefore(expiresAt);
  }

  private static TenantScope ownScope(ResolvedCredential credential) {
    UUID account = credential.accountId();
    return account == null
        ? TenantScope.org(credential.environment(), credential.organizationId())
        : TenantScope.account(credential.environment(), credential.organizationId(), account);
  }

  private static RequestActor actor(
      ResolvedCredential credential,
      PresentedKey presented,
      TenantScope scope,
      @Nullable UUID onBehalfOf) {
    Set<String> apiScopes = new HashSet<>(credential.scopes());
    if (scope.level() != TenantScope.Level.ORG) {
      apiScopes.removeAll(ORGANIZATION_ONLY_SCOPES);
    }
    return new RequestActor(
        credential.id(), scope, onBehalfOf, apiScopes, credential.expiresAt(), presented.keyId());
  }

  private static Optional<UUID> parseAccount(String text) {
    if (!UUID_TEXT.matcher(text).matches()) {
      return Optional.empty();
    }
    return Optional.of(UUID.fromString(text));
  }

  private static TransactionDefinition readOnly() {
    DefaultTransactionDefinition definition = new DefaultTransactionDefinition();
    definition.setReadOnly(true);
    return definition;
  }
}
