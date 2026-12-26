package io.github.okeimind.iam.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.github.okeimind.iam.AuthenticationResult;
import io.github.okeimind.iam.AuthenticationResult.Authenticated;
import io.github.okeimind.iam.AuthenticationResult.Refusal;
import io.github.okeimind.iam.CredentialCheckpoint;
import io.github.okeimind.iam.GeneratedApiKey;
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.iam.SecretHash;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionCallback;

/**
 * Ordem das checagens do autenticador, com o resolvedor, o repositório da conta-alvo e o {@code
 * TenantContext} simulados e o comparador espiado.
 */
class KeyAuthenticatorTest {

  private static final SecureApiKeyGenerator KEYS = new SecureApiKeyGenerator();
  private static final Instant NOW = Instant.parse("2026-05-04T10:00:00Z");

  private final UUID organization = UUID.randomUUID();
  private final UUID account = UUID.randomUUID();
  private final MutableClock clock = new MutableClock(NOW, ZoneOffset.UTC);
  private final CredentialResolver resolver = mock(CredentialResolver.class);
  private final TargetAccountRepository targets = mock(TargetAccountRepository.class);
  private final TenantContext tenants = mock(TenantContext.class);
  private final SecretComparator comparator = spy(new SecretComparator());

  private final List<Map.Entry<RequestActor, Instant>> uses = new ArrayList<>();

  private KeyAuthenticator authenticator;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    when(resolver.resolve(anyString())).thenReturn(Optional.empty());
    when(tenants.call(any(TenantScope.class), any(TransactionDefinition.class), any()))
        .thenAnswer(
            call -> ((TransactionCallback<Object>) call.getArgument(2)).doInTransaction(null));
    authenticator =
        new KeyAuthenticator(
            new CredentialCache(clock, 100),
            resolver,
            comparator,
            targets,
            tenants,
            clock,
            (actor, at) -> uses.add(Map.entry(actor, at)));
  }

  // Formato e comparação

  @Test
  void malformedHeaderIsRefusedWithoutDatabaseNorComparison() {
    assertThat(authenticate(List.of("Bearer not-a-key"))).isEqualTo(Refusal.UNAUTHENTICATED);
    assertThat(authenticate(List.of())).isEqualTo(Refusal.UNAUTHENTICATED);

    verify(resolver, never()).resolve(anyString());
    verify(comparator, never()).matches(any(), any());
  }

  @Test
  void unknownKeyIdStillRunsExactlyOneComparison() {
    GeneratedApiKey key = KEYS.generate("production");

    assertThat(authenticate(bearer(key))).isEqualTo(Refusal.UNAUTHENTICATED);

    verify(comparator, times(1)).matches(any(), eq(null));
    verify(comparator, times(1)).matches(any(), any());
  }

  @Test
  void wrongSecretForAnExistingKeyIdRunsExactlyOneComparison() {
    GeneratedApiKey key = KEYS.generate("production");
    GeneratedApiKey other = KEYS.generate("production");
    store(key, accountCredential(key.secretHash()));

    String forged = "Bearer ak_live_" + key.keyId() + "." + secretOf(other);

    assertThat(authenticator.authenticate(List.of(forged), null))
        .isEqualTo(Refusal.UNAUTHENTICATED);
    verify(comparator, times(1)).matches(any(), any());
  }

  @Test
  void validKeyRunsExactlyOneComparisonAndGivesTheOwnAccountScope() {
    GeneratedApiKey key = KEYS.generate("production");
    ResolvedCredential row = accountCredential(key.secretHash());
    store(key, row);

    RequestActor actor = actorOf(authenticate(bearer(key)));

    verify(comparator, times(1)).matches(any(), any());
    assertThat(actor.credentialId()).isEqualTo(row.id());
    assertThat(actor.scope()).isEqualTo(TenantScope.account("production", organization, account));
    assertThat(actor.onBehalfOf()).isNull();
    assertThat(actor.apiScopes()).containsExactlyInAnyOrder("envelopes:read", "envelopes:write");
  }

  /** O prazo e a parte pública da chave acompanham o ator, com conta-alvo ou sem ela. */
  @Test
  void theActorCarriesTheRecordedTermAndTheKeyId() {
    GeneratedApiKey permanent = KEYS.generate("production");
    GeneratedApiKey temporary = KEYS.generate("production");
    UUID target = UUID.randomUUID();
    Instant term = NOW.plusSeconds(60);
    store(permanent, accountCredential(permanent.secretHash()));
    store(
        temporary,
        new ResolvedCredential(
            UUID.randomUUID(),
            organization,
            null,
            "production",
            temporary.secretHash(),
            List.of("credentials:manage"),
            term,
            null,
            "active"));
    when(targets.statusOf(target)).thenReturn(Optional.of("active"));

    RequestActor own = actorOf(authenticate(bearer(permanent)));
    RequestActor named = actorOf(authenticator.authenticate(bearer(permanent), account.toString()));
    RequestActor org = actorOf(authenticate(bearer(temporary)));
    RequestActor acting = actorOf(authenticator.authenticate(bearer(temporary), target.toString()));

    assertThat(List.of(own, named)).extracting(RequestActor::expiresAt).containsOnlyNulls();
    assertThat(List.of(own, named)).extracting(RequestActor::keyId).containsOnly(permanent.keyId());
    assertThat(List.of(org, acting)).extracting(RequestActor::expiresAt).containsOnly(term);
    assertThat(List.of(org, acting))
        .extracting(RequestActor::keyId)
        .containsOnly(temporary.keyId());
    assertThat(own.toString()).doesNotContain(permanent.keyId());
  }

  @Test
  void organizationCredentialWithoutTargetGetsTheOrgScope() {
    GeneratedApiKey key = KEYS.generate("production");
    store(key, organizationCredential(key.secretHash(), "active"));

    RequestActor actor = actorOf(authenticate(bearer(key)));

    assertThat(actor.scope()).isEqualTo(TenantScope.org("production", organization));
    assertThat(actor.onBehalfOf()).isNull();
  }

  @Test
  void prefixOfTheOtherEnvironmentIsRefusedLikeAnInvalidKey() {
    GeneratedApiKey key = KEYS.generate("production");
    store(key, accountCredential(key.secretHash()));
    String swapped = "Bearer ak_test_" + key.keyId() + "." + secretOf(key);

    assertThat(authenticator.authenticate(List.of(swapped), null))
        .isEqualTo(Refusal.UNAUTHENTICATED);
  }

  @Test
  void cacheWarmedByAValidKeyDoesNotAcceptAWrongSecret() {
    GeneratedApiKey key = KEYS.generate("production");
    store(key, accountCredential(key.secretHash()));
    assertThat(authenticate(bearer(key))).isInstanceOf(Authenticated.class);

    String forged = "Bearer ak_live_" + key.keyId() + "." + secretOf(KEYS.generate("production"));

    assertThat(authenticator.authenticate(List.of(forged), null))
        .isEqualTo(Refusal.UNAUTHENTICATED);
    verify(resolver, times(1)).resolve(key.keyId());
  }

  // Falha informada a quem chama

  /** Com uma chave no formato, a falha só é informada depois da comparação do segredo. */
  @Test
  void failureIsReportedOnceWithTheKeyIdAfterTheComparison() {
    GeneratedApiKey known = KEYS.generate("production");
    store(known, accountCredential(known.secretHash()));
    GeneratedApiKey expired = KEYS.generate("production");
    store(expired, accountCredential(expired.secretHash(), NOW, "active", "active"));
    GeneratedApiKey swapped = KEYS.generate("production");
    store(swapped, accountCredential(swapped.secretHash()));
    GeneratedApiKey unknown = KEYS.generate("production");
    String secret = "." + secretOf(KEYS.generate("production"));
    Map<String, String> presented =
        Map.of(
            known.keyId(), "Bearer ak_live_" + known.keyId() + secret,
            expired.keyId(), bearer(expired).getFirst(),
            // O segredo certo com o prefixo do outro ambiente também conta para o key_id.
            swapped.keyId(), "Bearer ak_test_" + swapped.keyId() + "." + secretOf(swapped),
            unknown.keyId(), "Bearer ak_live_" + unknown.keyId() + secret);

    presented.forEach((keyId, header) -> {
      CredentialCheckpoint checkpoint = mock(CredentialCheckpoint.class);
      clearInvocations(comparator);

      assertThat(authenticator.authenticate(List.of(header), null, checkpoint))
          .isEqualTo(Refusal.UNAUTHENTICATED);

      InOrder order = inOrder(comparator, checkpoint);
      order.verify(comparator).matches(any(), any());
      order.verify(checkpoint).failed(keyId);
      verifyNoMoreInteractions(checkpoint);
    });
  }

  @Test
  void malformedHeaderIsReportedAsAFailureWithoutKeyId() {
    CredentialCheckpoint checkpoint = mock(CredentialCheckpoint.class);

    authenticator.authenticate(List.of("Bearer not-a-key"), null, checkpoint);

    verify(checkpoint).failed(null);
    verifyNoMoreInteractions(checkpoint);
  }

  @Test
  void validKeyReportsNoFailure() {
    GeneratedApiKey key = KEYS.generate("production");
    store(key, accountCredential(key.secretHash()));
    CredentialCheckpoint checkpoint = mock(CredentialCheckpoint.class);
    when(checkpoint.admit(any())).thenReturn(true);

    assertThat(authenticator.authenticate(bearer(key), null, checkpoint))
        .isInstanceOf(Authenticated.class);

    verify(checkpoint, never()).failed(any());
  }

  // Expiração e estados

  @Test
  void expirationIsCheckedAgainstTheClockOnEveryRequestEvenFromTheCache() {
    GeneratedApiKey key = KEYS.generate("production");
    store(key, accountCredential(key.secretHash(), NOW.plusSeconds(5), "active", "active"));

    assertThat(authenticate(bearer(key))).isInstanceOf(Authenticated.class);
    clock.advance(Duration.ofSeconds(5));

    assertThat(authenticate(bearer(key))).isEqualTo(Refusal.UNAUTHENTICATED);
    verify(resolver, times(1)).resolve(key.keyId());
  }

  @Test
  void deactivatedOrganizationIsForbiddenForAccountAndOrganizationCredentials() {
    GeneratedApiKey accountKey = KEYS.generate("production");
    GeneratedApiKey orgKey = KEYS.generate("sandbox");
    store(accountKey, accountCredential(accountKey.secretHash(), null, "active", "deactivated"));
    store(orgKey, organizationCredential(orgKey.secretHash(), "deactivated", "sandbox"));

    assertThat(authenticate(bearer(accountKey))).isEqualTo(Refusal.FORBIDDEN);
    assertThat(authenticate(bearer(orgKey))).isEqualTo(Refusal.FORBIDDEN);
    assertThat(authenticator.authenticate(bearer(orgKey), account.toString()))
        .isEqualTo(Refusal.FORBIDDEN);
    verify(tenants, never()).call(any(), any(TransactionDefinition.class), any());
  }

  @Test
  void expiredCredentialOfADeactivatedOrganizationIsUnauthorized() {
    GeneratedApiKey key = KEYS.generate("production");
    store(key, accountCredential(key.secretHash(), NOW, "active", "deactivated"));

    assertThat(authenticate(bearer(key))).isEqualTo(Refusal.UNAUTHENTICATED);
  }

  @Test
  void deactivatedAccountIsForbidden() {
    GeneratedApiKey key = KEYS.generate("production");
    store(key, accountCredential(key.secretHash(), null, "deactivated", "active"));

    assertThat(authenticate(bearer(key))).isEqualTo(Refusal.FORBIDDEN);
  }

  // Conta-alvo

  @Test
  void targetAccountIsCheckedInTheOrgScopeAndThenDeclaredAsAccountScope() {
    GeneratedApiKey key = KEYS.generate("production");
    store(key, organizationCredential(key.secretHash(), "active"));
    UUID target = UUID.randomUUID();
    when(targets.statusOf(target)).thenReturn(Optional.of("active"));

    RequestActor actor = actorOf(authenticator.authenticate(bearer(key), target.toString()));

    verify(tenants)
        .call(
            eq(TenantScope.org("production", organization)),
            any(TransactionDefinition.class),
            any());
    assertThat(actor.scope()).isEqualTo(TenantScope.account("production", organization, target));
    assertThat(actor.onBehalfOf()).isEqualTo(target);
  }

  @Test
  void targetAccountTheOrgScopeDoesNotSeeIsNotFound() {
    GeneratedApiKey key = KEYS.generate("production");
    store(key, organizationCredential(key.secretHash(), "active"));
    when(targets.statusOf(any())).thenReturn(Optional.empty());

    assertThat(authenticator.authenticate(bearer(key), UUID.randomUUID().toString()))
        .isEqualTo(Refusal.NOT_FOUND);
  }

  @Test
  void deactivatedTargetAccountIsForbidden() {
    GeneratedApiKey key = KEYS.generate("production");
    store(key, organizationCredential(key.secretHash(), "active"));
    when(targets.statusOf(any())).thenReturn(Optional.of("deactivated"));

    assertThat(authenticator.authenticate(bearer(key), UUID.randomUUID().toString()))
        .isEqualTo(Refusal.FORBIDDEN);
  }

  @Test
  void malformedTargetAccountIsNotFoundWithoutDatabase() {
    GeneratedApiKey key = KEYS.generate("production");
    store(key, organizationCredential(key.secretHash(), "active"));

    for (String target :
        List.of("", "x", UUID.randomUUID().toString().toUpperCase(), "' OR 1=1 --")) {
      assertThat(authenticator.authenticate(bearer(key), target)).isEqualTo(Refusal.NOT_FOUND);
    }
    verify(tenants, never()).call(any(), any(TransactionDefinition.class), any());
  }

  @Test
  void accountCredentialNamingAnotherAccountIsNotFoundAndItsOwnIsAccepted() {
    GeneratedApiKey key = KEYS.generate("production");
    store(key, accountCredential(key.secretHash()));

    assertThat(authenticator.authenticate(bearer(key), UUID.randomUUID().toString()))
        .isEqualTo(Refusal.NOT_FOUND);
    RequestActor own = actorOf(authenticator.authenticate(bearer(key), account.toString()));
    assertThat(own.scope()).isEqualTo(TenantScope.account("production", organization, account));
    assertThat(own.onBehalfOf()).isNull();
    verify(tenants, never()).call(any(), any(TransactionDefinition.class), any());
  }

  @Test
  void organizationOnlyScopeReachesOnlyTheOrgScope() {
    GeneratedApiKey orgKey = KEYS.generate("production");
    GeneratedApiKey accountKey = KEYS.generate("production");
    store(orgKey, organizationCredential(orgKey.secretHash(), "active"));
    store(
        accountKey,
        new ResolvedCredential(
            UUID.randomUUID(),
            organization,
            account,
            "production",
            accountKey.secretHash(),
            List.of("accounts:manage", "envelopes:read"),
            null,
            "active",
            "active"));
    UUID target = UUID.randomUUID();
    when(targets.statusOf(target)).thenReturn(Optional.of("active"));

    assertThat(actorOf(authenticate(bearer(orgKey))).apiScopes()).contains("accounts:manage");
    assertThat(actorOf(authenticator.authenticate(bearer(orgKey), target.toString())).apiScopes())
        .containsExactly("envelopes:read");
    assertThat(actorOf(authenticate(bearer(accountKey))).apiScopes())
        .containsExactly("envelopes:read");
  }

  @Test
  void actorTextLeavesIdentifiersOut() {
    GeneratedApiKey key = KEYS.generate("production");
    store(key, accountCredential(key.secretHash()));

    RequestActor actor = actorOf(authenticate(bearer(key)));

    assertThat(actor).hasToString("RequestActor[redacted]");
  }

  // Último uso

  @Test
  void eachAuthenticatedRequestIsNotedWithItsActorAndTheClock() {
    GeneratedApiKey key = KEYS.generate("production");
    store(key, organizationCredential(key.secretHash(), "active"));
    UUID target = UUID.randomUUID();
    when(targets.statusOf(target)).thenReturn(Optional.of("active"));

    RequestActor own = actorOf(authenticate(bearer(key)));
    clock.advance(Duration.ofSeconds(2));
    RequestActor acting = actorOf(authenticator.authenticate(bearer(key), target.toString()));

    assertThat(uses).containsExactly(Map.entry(own, NOW), Map.entry(acting, NOW.plusSeconds(2)));
  }

  @Test
  void refusedRequestsAreNotAUse() {
    GeneratedApiKey key = KEYS.generate("production");
    store(key, accountCredential(key.secretHash()));
    GeneratedApiKey expired = KEYS.generate("production");
    store(expired, accountCredential(expired.secretHash(), NOW, "active", "active"));
    GeneratedApiKey inactive = KEYS.generate("production");
    store(inactive, accountCredential(inactive.secretHash(), null, "deactivated", "active"));
    String forged = "Bearer ak_live_" + key.keyId() + "." + secretOf(KEYS.generate("production"));

    authenticate(List.of("Bearer not-a-key"));
    authenticate(List.of(forged));
    authenticate(bearer(expired));
    authenticate(bearer(inactive));
    authenticator.authenticate(bearer(key), UUID.randomUUID().toString());
    authenticator.authenticate(bearer(key), null, mock(CredentialCheckpoint.class));

    assertThat(uses).isEmpty();
  }

  // Apoio

  private AuthenticationResult authenticate(List<@Nullable String> header) {
    return authenticator.authenticate(header, null);
  }

  private static List<@Nullable String> bearer(GeneratedApiKey key) {
    return List.of("Bearer " + key.key().reveal());
  }

  private static String secretOf(GeneratedApiKey key) {
    String text = key.key().reveal();
    return text.substring(text.indexOf('.') + 1);
  }

  private void store(GeneratedApiKey key, ResolvedCredential row) {
    when(resolver.resolve(key.keyId())).thenReturn(Optional.of(row));
  }

  private static RequestActor actorOf(AuthenticationResult result) {
    assertThat(result).isInstanceOf(Authenticated.class);
    return ((Authenticated) result).actor();
  }

  private ResolvedCredential accountCredential(SecretHash hash) {
    return accountCredential(hash, null, "active", "active");
  }

  private ResolvedCredential accountCredential(
      SecretHash hash, @Nullable Instant expiresAt, String accountStatus, String orgStatus) {
    return new ResolvedCredential(
        UUID.randomUUID(),
        organization,
        account,
        "production",
        hash,
        List.of("envelopes:read", "envelopes:write"),
        expiresAt,
        accountStatus,
        orgStatus);
  }

  private ResolvedCredential organizationCredential(SecretHash hash, String orgStatus) {
    return organizationCredential(hash, orgStatus, "production");
  }

  private ResolvedCredential organizationCredential(
      SecretHash hash, String orgStatus, String environment) {
    return new ResolvedCredential(
        UUID.randomUUID(),
        organization,
        null,
        environment,
        hash,
        List.of("accounts:manage", "envelopes:read"),
        null,
        null,
        orgStatus);
  }
}
