package io.github.okeimind.api.paging;

import io.github.okeimind.iam.ApiKeyAuthenticator;
import io.github.okeimind.iam.AuthenticationResult;
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.tenancy.TenantScope;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/**
 * Contexto das listagens de teste, sem banco: a {@link MemoryRows}, o {@link PagingTestController}
 * e um autenticador só de teste com um chamador por dono. A organização tem duas contas irmãs em
 * {@code production}; outra organização tem uma conta; a credencial de organização existe nos dois
 * ambientes. Os ids e os valores do {@code Authorization} são gerados a cada execução.
 */
@TestConfiguration(proxyBeanMethods = false)
@Import(PagingTestController.class)
public class PagingTestConfiguration {

  static final UUID ORGANIZATION = UUID.randomUUID();
  static final UUID OTHER_ORGANIZATION = UUID.randomUUID();
  static final UUID ACCOUNT_A = UUID.randomUUID();
  static final UUID ACCOUNT_B = UUID.randomUUID();
  static final UUID OTHER_ACCOUNT = UUID.randomUUID();

  /** Quem chama, com o escopo que a autenticação daria. */
  enum Caller {
    ACCOUNT_A(TenantScope.account("production", ORGANIZATION, PagingTestConfiguration.ACCOUNT_A)),
    ACCOUNT_B(TenantScope.account("production", ORGANIZATION, PagingTestConfiguration.ACCOUNT_B)),
    OTHER_ORGANIZATION_ACCOUNT(
        TenantScope.account("production", OTHER_ORGANIZATION, OTHER_ACCOUNT)),
    ORGANIZATION_PRODUCTION(TenantScope.org("production", ORGANIZATION)),
    ORGANIZATION_SANDBOX(TenantScope.org("sandbox", ORGANIZATION));

    final TenantScope scope;
    final String authorization = "Bearer " + randomHex();

    Caller(TenantScope scope) {
      this.scope = scope;
    }
  }

  /** Valor do {@code Authorization} da conta A, para os testes de outros pacotes. */
  public static String accountAuthorization() {
    return Caller.ACCOUNT_A.authorization;
  }

  @Bean
  MemoryRows memoryRows() {
    return new MemoryRows();
  }

  /**
   * Autenticador de teste: o valor do {@code Authorization} escolhe o chamador. A credencial de
   * organização com {@code account_id} de uma conta dela em {@code production} age nessa conta,
   * como na autenticação real.
   */
  @Bean
  ApiKeyAuthenticator pagingTestAuthenticator() {
    Map<UUID, UUID> accountsOfTheOrganization =
        Map.of(ACCOUNT_A, ORGANIZATION, ACCOUNT_B, ORGANIZATION);
    return (values, target) -> {
      if (values.size() != 1) {
        return AuthenticationResult.Refusal.UNAUTHENTICATED;
      }
      for (Caller caller : Caller.values()) {
        if (caller.authorization.equals(values.getFirst())) {
          TenantScope scope = caller.scope;
          UUID onBehalfOf = null;
          if (target != null) {
            UUID account;
            try {
              account = UUID.fromString(target);
            } catch (IllegalArgumentException invalid) {
              return AuthenticationResult.Refusal.NOT_FOUND;
            }
            if (scope.level() != TenantScope.Level.ORG
                || !"production".equals(scope.environment())
                || !scope.organizationId().equals(accountsOfTheOrganization.get(account))) {
              return AuthenticationResult.Refusal.NOT_FOUND;
            }
            scope = TenantScope.account("production", scope.organizationId(), account);
            onBehalfOf = account;
          }
          return new AuthenticationResult.Authenticated(
              new RequestActor(UUID.randomUUID(), scope, onBehalfOf, Set.of("envelopes:read")));
        }
      }
      return AuthenticationResult.Refusal.UNAUTHENTICATED;
    };
  }

  private static String randomHex() {
    byte[] bytes = new byte[24];
    new SecureRandom().nextBytes(bytes);
    return HexFormat.of().formatHex(bytes);
  }
}
