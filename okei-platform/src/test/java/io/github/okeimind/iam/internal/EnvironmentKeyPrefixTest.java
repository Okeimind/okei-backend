package io.github.okeimind.iam.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.okeimind.iam.AuthenticationResult;
import io.github.okeimind.iam.AuthenticationResult.Authenticated;
import io.github.okeimind.iam.AuthenticationResult.Refusal;
import io.github.okeimind.iam.GeneratedApiKey;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantScope;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionCallback;

/**
 * O prefixo da chave de API só confere o ambiente: o ambiente do escopo vem da linha da credencial.
 * Corpus fixo no teste, com prefixos válidos, trocados, em maiúsculas, com espaço e vazios.
 */
class EnvironmentKeyPrefixTest {

  private static final SecureApiKeyGenerator KEYS = new SecureApiKeyGenerator();
  private static final Instant NOW = Instant.parse("2026-05-04T10:00:00Z");

  private final UUID organization = UUID.randomUUID();
  private final UUID productionAccount = UUID.randomUUID();
  private final UUID sandboxAccount = UUID.randomUUID();
  private final MutableClock clock = new MutableClock(NOW, ZoneOffset.UTC);
  private final CredentialResolver resolver = mock(CredentialResolver.class);
  private final TenantContext tenants = mock(TenantContext.class);

  private KeyAuthenticator authenticator;
  private GeneratedApiKey productionKey;
  private GeneratedApiKey sandboxKey;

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
            new SecretComparator(),
            mock(TargetAccountRepository.class),
            tenants,
            clock,
            CredentialUses.NONE);
    productionKey = KEYS.generate("production");
    sandboxKey = KEYS.generate("sandbox");
    when(resolver.resolve(productionKey.keyId()))
        .thenReturn(Optional.of(row(productionKey, productionAccount, "production")));
    when(resolver.resolve(sandboxKey.keyId()))
        .thenReturn(Optional.of(row(sandboxKey, sandboxAccount, "sandbox")));
  }

  /** Cabeçalhos recusados pelo analisador, com o prefixo fora da forma exata. */
  private Map<String, String> malformedPrefixes(GeneratedApiKey key) {
    String rest = key.keyId() + "." + secretOf(key);
    Map<String, String> corpus = new LinkedHashMap<>();
    corpus.put("live em maiúsculas", "Bearer ak_LIVE_" + rest);
    corpus.put("test em maiúsculas", "Bearer ak_TEST_" + rest);
    corpus.put("prefixo inteiro em maiúsculas", "Bearer AK_LIVE_" + rest);
    corpus.put("test com inicial maiúscula", "Bearer ak_Test_" + rest);
    corpus.put("prod", "Bearer ak_prod_" + rest);
    corpus.put("sandbox por extenso", "Bearer ak_sandbox_" + rest);
    corpus.put("production por extenso", "Bearer ak_production_" + rest);
    corpus.put("sem sublinhado", "Bearer ak_live" + rest);
    corpus.put("sem ambiente", "Bearer ak__" + rest);
    corpus.put("prefixo vazio", "Bearer " + rest);
    corpus.put("espaço antes do prefixo", "Bearer  ak_live_" + rest);
    corpus.put("espaço depois do prefixo", "Bearer ak_live_ " + rest);
    corpus.put("espaço dentro do prefixo", "Bearer ak_ live_" + rest);
    corpus.put("espaço no fim", "Bearer ak_live_" + rest + " ");
    corpus.put("cabeçalho vazio", "");
    corpus.put("só o esquema", "Bearer ");
    return corpus;
  }

  @Test
  void validPrefixesGiveTheEnvironmentOfTheirOwnRow() {
    assertThat(scopeOf(authenticate("Bearer " + productionKey.key().reveal())))
        .isEqualTo(TenantScope.account("production", organization, productionAccount));
    assertThat(scopeOf(authenticate("Bearer " + sandboxKey.key().reveal())))
        .isEqualTo(TenantScope.account("sandbox", organization, sandboxAccount));
    assertThat(scopeOf(authenticate("bearer " + sandboxKey.key().reveal())).environment())
        .isEqualTo("sandbox");
  }

  @Test
  void malformedPrefixIsRefusedByTheParserBeforeTheDatabase() {
    for (GeneratedApiKey key : List.of(productionKey, sandboxKey)) {
      malformedPrefixes(key)
          .forEach((name, header) -> {
            assertThat(ApiKeyParser.parse(List.of(header))).as(name).isEmpty();
            assertThat(authenticate(header)).as(name).isEqualTo(Refusal.UNAUTHENTICATED);
          });
    }
  }

  /**
   * A chave de produção com o prefixo do sandbox, e o contrário, recebem a mesma recusa de uma
   * chave desconhecida, também com a linha já no cache.
   */
  @Test
  void swappedPrefixIsTheSameRefusalAsAnUnknownKeyEvenWithTheRowInTheCache() {
    String productionAsSandbox = swap(productionKey, "ak_live_", "ak_test_");
    String sandboxAsProduction = swap(sandboxKey, "ak_test_", "ak_live_");
    AuthenticationResult unknown =
        authenticate("Bearer " + KEYS.generate("sandbox").key().reveal());

    assertThat(unknown).isEqualTo(Refusal.UNAUTHENTICATED);
    assertThat(authenticate(productionAsSandbox)).isEqualTo(unknown);
    assertThat(authenticate(sandboxAsProduction)).isEqualTo(unknown);

    // Linha das duas no cache: o prefixo trocado continua recusado.
    authenticate("Bearer " + productionKey.key().reveal());
    authenticate("Bearer " + sandboxKey.key().reveal());
    assertThat(authenticate(productionAsSandbox)).isEqualTo(unknown);
    assertThat(authenticate(sandboxAsProduction)).isEqualTo(unknown);
  }

  /**
   * O prefixo trocado com o {@code key_id} de uma credencial do outro ambiente nunca autentica, e o
   * ambiente do escopo aceito é sempre o da linha.
   */
  @Test
  void environmentOfTheScopeNeverComesFromThePrefix() {
    for (GeneratedApiKey key : List.of(productionKey, sandboxKey)) {
      for (String prefix : List.of("ak_live_", "ak_test_")) {
        String header = "Bearer " + prefix + key.keyId() + "." + secretOf(key);
        AuthenticationResult result = authenticate(header);
        if (key.key().reveal().startsWith(prefix)) {
          assertThat(scopeOf(result).environment()).isEqualTo(key.environment());
        } else {
          assertThat(result).isEqualTo(Refusal.UNAUTHENTICATED);
        }
      }
    }
  }

  @Test
  void generatorRefusesEnvironmentsOutsideProductionAndSandbox() {
    for (String environment :
        List.of(
            "",
            " ",
            "prod",
            "live",
            "test",
            "sbx",
            "staging",
            "local",
            "Production",
            "SANDBOX",
            " production",
            "sandbox ",
            "production\n")) {
      assertThatThrownBy(() -> KEYS.generate(environment))
          .as(environment)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("environment must be production or sandbox");
    }
    assertThat(KEYS.generate("production").key().reveal()).startsWith("ak_live_");
    assertThat(KEYS.generate("sandbox").key().reveal()).startsWith("ak_test_");
  }

  // Apoio

  private AuthenticationResult authenticate(@Nullable String header) {
    return authenticator.authenticate(java.util.Collections.singletonList(header), null);
  }

  private static TenantScope scopeOf(AuthenticationResult result) {
    assertThat(result).isInstanceOf(Authenticated.class);
    return ((Authenticated) result).actor().scope();
  }

  private static String swap(GeneratedApiKey key, String from, String to) {
    String text = key.key().reveal();
    assertThat(text).startsWith(from);
    return "Bearer " + to + text.substring(from.length());
  }

  private static String secretOf(GeneratedApiKey key) {
    String text = key.key().reveal();
    return text.substring(text.indexOf('.') + 1);
  }

  private ResolvedCredential row(GeneratedApiKey key, UUID account, String environment) {
    return new ResolvedCredential(
        UUID.randomUUID(),
        organization,
        account,
        environment,
        key.secretHash(),
        List.of("envelopes:read"),
        null,
        "active",
        "active");
  }
}
