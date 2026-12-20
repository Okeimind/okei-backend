package io.github.okeimind.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.tenancy.TenantContextException.Reason;
import io.github.okeimind.tenancy.TenantScope.Level;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** O escopo de tenant é validado na criação, antes de qualquer acesso ao banco. */
class TenantScopeTest {

  private static final UUID ORGANIZATION = UUID.randomUUID();
  private static final UUID ACCOUNT = UUID.randomUUID();

  static Stream<Arguments> invalidScopes() {
    return Stream.of(
        Arguments.of("escopo account sem conta", Level.ACCOUNT, "production", ORGANIZATION, null),
        Arguments.of("escopo org com conta", Level.ORG, "production", ORGANIZATION, ACCOUNT),
        Arguments.of("escopo nulo", null, "production", ORGANIZATION, null),
        Arguments.of("ambiente nulo", Level.ORG, null, ORGANIZATION, null),
        Arguments.of("ambiente vazio", Level.ACCOUNT, "", ORGANIZATION, ACCOUNT),
        Arguments.of("ambiente desconhecido", Level.ORG, "staging", ORGANIZATION, null),
        Arguments.of("ambiente em maiúsculas", Level.ORG, "PRODUCTION", ORGANIZATION, null),
        Arguments.of("organização nula", Level.ORG, "sandbox", null, null),
        Arguments.of("organização nula com conta", Level.ACCOUNT, "sandbox", null, ACCOUNT));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidScopes")
  void invalidCombinationFailsWithTheTenantContextException(
      String description,
      @Nullable Level level,
      @Nullable String environment,
      @Nullable UUID organizationId,
      @Nullable UUID accountId) {
    assertThatThrownBy(() -> new TenantScope(level, environment, organizationId, accountId))
        .isInstanceOfSatisfying(
            TenantContextException.class,
            error -> assertThat(error.reason()).isEqualTo(Reason.INVALID_SCOPE));
  }

  @Test
  void factoriesRefuseMissingValues() {
    assertThatThrownBy(() -> TenantScope.account("production", ORGANIZATION, null))
        .isInstanceOf(TenantContextException.class);
    assertThatThrownBy(() -> TenantScope.org("production", null))
        .isInstanceOf(TenantContextException.class);
    assertThatThrownBy(() -> TenantScope.org("", ORGANIZATION))
        .isInstanceOf(TenantContextException.class);
  }

  @Test
  void validScopesKeepTheirValues() {
    assertThat(TenantScope.org("sandbox", ORGANIZATION))
        .isEqualTo(new TenantScope(Level.ORG, "sandbox", ORGANIZATION, null));
    assertThat(TenantScope.account("production", ORGANIZATION, ACCOUNT).accountId())
        .isEqualTo(ACCOUNT);
  }

  @Test
  void theLevelIsTypedAndNoScopeIsBuiltFromFreeText() {
    assertThat(Level.values()).containsExactly(Level.ORG, Level.ACCOUNT);
    // O nível entra só como constante: nenhum construtor ou fábrica recebe o nível como texto.
    for (Constructor<?> constructor : TenantScope.class.getConstructors()) {
      assertThat(constructor.getParameterTypes()[0]).isEqualTo(Level.class);
    }
    List<String> factories =
        Arrays.stream(TenantScope.class.getMethods())
            .filter(method -> Modifier.isStatic(method.getModifiers()))
            .filter(method -> method.getReturnType() == TenantScope.class)
            .map(Method::getName)
            .toList();
    assertThat(factories).containsExactlyInAnyOrder("org", "account");
  }

  /**
   * Todo método que roda trabalho recebe o escopo. A única exceção é {@code currentScope}, que não
   * roda trabalho nem abre contexto: só lê o escopo da chamada em curso.
   */
  @Test
  void theTenantContextHasNoMethodWithoutAScope() {
    assertThat(TenantContext.class.getMethods())
        .filteredOn(method -> !method.getName().equals("currentScope"))
        .isNotEmpty()
        .allSatisfy(method -> assertThat(method.getParameterTypes()).contains(TenantScope.class));
    assertThat(TenantContext.class.getMethods())
        .filteredOn(method -> method.getParameterCount() == 0)
        .singleElement()
        .satisfies(method -> {
          assertThat(method.getName()).isEqualTo("currentScope");
          assertThat(method.getReturnType()).isEqualTo(TenantScope.class);
        });
  }

  @Test
  void textOfTheScopeAndOfTheExceptionCarriesNoTenantValue() {
    TenantScope scope = TenantScope.account("production", ORGANIZATION, ACCOUNT);
    assertThat(scope.toString())
        .doesNotContain(ORGANIZATION.toString())
        .doesNotContain(ACCOUNT.toString())
        .doesNotContain("production")
        .doesNotContainIgnoringCase("account");
    for (Reason reason : Reason.values()) {
      assertThat(new TenantContextException(reason).getMessage())
          .doesNotContainPattern("(?i)\\b(org|account|production|sandbox|select)\\b")
          .doesNotContain("open_tenant_context");
    }
  }
}
