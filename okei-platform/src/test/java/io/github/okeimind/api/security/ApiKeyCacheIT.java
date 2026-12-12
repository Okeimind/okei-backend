package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.PRODUCTION;
import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.CredentialFixtures.Credential;
import io.github.okeimind.iam.ApiKeyAuthenticator;
import io.github.okeimind.iam.AuthenticationResult.Refusal;
import io.github.okeimind.iam.GeneratedApiKey;
import io.github.okeimind.iam.internal.SecureApiKeyGenerator;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/**
 * Cache de 15 segundos da {@code resolve_credential} com o relógio simulado: revogação, conta e
 * organização desativadas valem em até 16 segundos; a expiração é conferida a cada requisição; o
 * cache não guarda o segredo nem o resultado da comparação; tem teto; e a autenticação não escreve
 * em {@code api_credential}.
 */
@TestPropertySource(properties = "okei.iam.credential-cache.max-entries=" + ApiKeyCacheIT.CEILING)
class ApiKeyCacheIT extends ApiTestBase {

  static final int CEILING = 50;

  private static final SecureApiKeyGenerator KEYS = new SecureApiKeyGenerator();
  private static final Pattern UPDATE_OF_CREDENTIALS =
      Pattern.compile("(?is).*\\bupdate\\s+(public\\.)?\"?api_credential\\b.*");

  /** Organização e conta novas, só deste teste, e uma credencial de conta. */
  private record Tenant(UUID organization, UUID account, Credential credential) {}

  private Tenant newTenant() throws SQLException {
    UUID organization = UUID.randomUUID();
    UUID account = UUID.randomUUID();
    db.createOrganization(organization, ApiFixtures.START);
    db.createAccount(account, organization, PRODUCTION, ApiFixtures.START);
    db.insertBait(organization, account, PRODUCTION, "cache");
    return new Tenant(
        organization,
        account,
        db.createCredential(ApiFixtures.account(organization, account, PRODUCTION)));
  }

  private int status(Credential credential) {
    return http.get("/v1/test/baits", bearer(credential)).statusCode();
  }

  // Revogação e estados

  @Test
  void revocationAtOneSecondCountsAtTheLatestAtSixteenSeconds() throws Exception {
    Tenant tenant = newTenant();
    Instant start = clock.instant();
    assertThat(status(tenant.credential())).isEqualTo(200);

    clock.advance(Duration.ofSeconds(1));
    db.revoke(tenant.credential().id(), clock.instant());
    clock.set(start.plusSeconds(14));
    assertThat(status(tenant.credential())).as("still in the cache").isEqualTo(200);

    clock.set(start.plusSeconds(16));
    assertThat(status(tenant.credential())).isEqualTo(401);
  }

  @Test
  void deactivatedAccountBecomesForbiddenWithinSixteenSecondsAndComesBack() throws Exception {
    Tenant tenant = newTenant();
    Instant start = clock.instant();
    assertThat(status(tenant.credential())).isEqualTo(200);

    clock.advance(Duration.ofSeconds(1));
    db.setAccountStatus(tenant.account(), "deactivated");
    clock.set(start.plusSeconds(16));
    assertThat(status(tenant.credential())).isEqualTo(403);

    db.setAccountStatus(tenant.account(), "active");
    clock.advance(PAST_THE_CACHE);
    assertThat(status(tenant.credential())).isEqualTo(200);
  }

  @Test
  void deactivatedOrganizationBecomesForbiddenWithinSixteenSecondsAndComesBack() throws Exception {
    Tenant tenant = newTenant();
    Instant start = clock.instant();
    assertThat(status(tenant.credential())).isEqualTo(200);

    clock.advance(Duration.ofSeconds(1));
    db.setOrganizationStatus(tenant.organization(), "deactivated");
    clock.set(start.plusSeconds(16));
    assertThat(status(tenant.credential())).isEqualTo(403);

    db.setOrganizationStatus(tenant.organization(), "active");
    clock.advance(PAST_THE_CACHE);
    assertThat(status(tenant.credential())).isEqualTo(200);
  }

  @Test
  void expirationIsCheckedOnEveryRequestEvenWithTheEntryInTheCache() throws Exception {
    UUID organization = UUID.randomUUID();
    UUID account = UUID.randomUUID();
    db.createOrganization(organization, ApiFixtures.START);
    db.createAccount(account, organization, PRODUCTION, ApiFixtures.START);
    Credential credential =
        db.createCredential(
            ApiFixtures.account(organization, account, PRODUCTION)
                .expiringAt(clock.instant().plusSeconds(5)));
    assertThat(status(credential)).isEqualTo(200);
    recording().clear();

    clock.advance(Duration.ofSeconds(5));

    assertThat(status(credential)).isEqualTo(401);
    assertThat(recording().statements()).noneMatch(sql -> sql.contains("resolve_credential"));
  }

  // O que o cache guarda

  @Test
  void entryWarmedByAValidKeyDoesNotAcceptAWrongSecret() throws Exception {
    Tenant tenant = newTenant();
    assertThat(status(tenant.credential())).isEqualTo(200);
    GeneratedApiKey other = KEYS.generate("production");
    String otherSecret = other.key().reveal().substring(other.key().reveal().indexOf('.') + 1);
    recording().clear();

    int forged =
        http.get(
                "/v1/test/baits",
                "Bearer ak_live_" + tenant.credential().keyId() + "." + otherSecret)
            .statusCode();

    assertThat(forged).isEqualTo(401);
    assertThat(recording().statements()).noneMatch(sql -> sql.contains("resolve_credential"));
    assertThat(status(tenant.credential())).isEqualTo(200);
  }

  @Test
  void unknownKeyIdsDoNotGrowTheCacheAndKnownOnesStopAtTheCeiling() throws Exception {
    ApiKeyAuthenticator production = counting().delegate();
    int before = cacheSize(production);

    for (int i = 0; i < 2_000; i++) {
      GeneratedApiKey unknown = KEYS.generate("production");
      assertThat(production.authenticate(List.of("Bearer " + unknown.key().reveal()), null))
          .isEqualTo(Refusal.UNAUTHENTICATED);
    }
    assertThat(cacheSize(production)).isEqualTo(before);

    for (int i = 0; i < CEILING + 10; i++) {
      Tenant tenant = newTenant();
      assertThat(status(tenant.credential())).isEqualTo(200);
      assertThat(cacheSize(production)).isLessThanOrEqualTo(CEILING);
    }
    assertThat(cacheSize(production)).isEqualTo(CEILING);
  }

  // Linha quente

  @Test
  void authenticationNeverUpdatesTheCredentialTable() throws Exception {
    Tenant tenant = newTenant();
    recording().clear();

    for (int i = 0; i < 100; i++) {
      if (i % 10 == 0) {
        clock.advance(PAST_THE_CACHE);
      }
      assertThat(status(tenant.credential())).isEqualTo(200);
      http.get("/v1/test/baits", bearer(f.x1Revoked));
    }

    List<String> statements = recording().statements();
    assertThat(statements).anyMatch(sql -> sql.contains("resolve_credential"));
    assertThat(statements).noneMatch(sql -> UPDATE_OF_CREDENTIALS.matcher(sql).matches());
    assertThat(statements)
        .noneMatch(sql -> sql.toLowerCase(java.util.Locale.ROOT).contains("last_used_at"));
  }

  /** Tamanho do cache do autenticador de produção, lido por reflexão só no teste. */
  private static int cacheSize(ApiKeyAuthenticator authenticator) throws Exception {
    Field field = authenticator.getClass().getDeclaredField("cache");
    field.setAccessible(true);
    Object cache = field.get(authenticator);
    Method size = cache.getClass().getDeclaredMethod("size");
    size.setAccessible(true);
    return (int) size.invoke(cache);
  }
}
