package io.github.okeimind.api.contract;

import io.github.okeimind.iam.ApiKeyAuthenticator;
import io.github.okeimind.iam.AuthenticationResult;
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.iam.TestActors;
import io.github.okeimind.tenancy.TenantScope;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Autenticador só de teste, para o contexto das iscas, que não sobe banco: aceita o valor gerado
 * nesta execução e dá ao ator todos os escopos da API. O resto recebe 401.
 */
@TestConfiguration(proxyBeanMethods = false)
class StubApiKeyAuthentication {

  /** Valor do cabeçalho {@code Authorization} aceito, gerado a cada execução. */
  static final String AUTHORIZATION = "Bearer " + randomHex();

  @Bean
  ApiKeyAuthenticator stubApiKeyAuthenticator() {
    RequestActor actor =
        TestActors.of(
            UUID.randomUUID(),
            TenantScope.account("sandbox", UUID.randomUUID(), UUID.randomUUID()),
            null,
            ContractStructure.SCOPES);
    return (values, target) ->
        values.size() == 1 && AUTHORIZATION.equals(values.get(0))
            ? new AuthenticationResult.Authenticated(actor)
            : AuthenticationResult.Refusal.UNAUTHENTICATED;
  }

  private static String randomHex() {
    byte[] bytes = new byte[24];
    new SecureRandom().nextBytes(bytes);
    return HexFormat.of().formatHex(bytes);
  }
}
