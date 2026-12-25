package io.github.okeimind.iam.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.iam.ScopeNotGrantableException;
import io.github.okeimind.iam.TestActors;
import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorStatus;
import io.github.okeimind.shared.FieldViolation;
import io.github.okeimind.tenancy.TenantScope;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Ninguém concede escopo que não tem. Os sete escopos estão fixos no teste. */
class CredentialScopePolicyTest {

  private static final List<String> ALL =
      List.of(
          "envelopes:read",
          "envelopes:write",
          "files:write",
          "webhooks:manage",
          "credentials:manage",
          "accounts:manage",
          "usage:read");

  private static final UUID ORGANIZATION = UUID.randomUUID();
  private static final UUID ACCOUNT = UUID.randomUUID();

  private static RequestActor organization(String... scopes) {
    return TestActors.of(
        UUID.randomUUID(), TenantScope.org("production", ORGANIZATION), null, Set.of(scopes));
  }

  private static RequestActor account(String... scopes) {
    return TestActors.of(
        UUID.randomUUID(),
        TenantScope.account("production", ORGANIZATION, ACCOUNT),
        null,
        Set.of(scopes));
  }

  private static RequestActor organizationActingForTheAccount(String... scopes) {
    return TestActors.of(
        UUID.randomUUID(),
        TenantScope.account("production", ORGANIZATION, ACCOUNT),
        ACCOUNT,
        Set.of(scopes));
  }

  @Test
  void scopesOfTheCreatorAreGranted() {
    assertThat(CredentialScopePolicy.grant(organization(ALL.toArray(String[]::new)), ALL))
        .containsExactlyElementsOf(ALL);
    assertThat(
            CredentialScopePolicy.grant(
                account("credentials:manage", "envelopes:read"), List.of("envelopes:read")))
        .containsExactly("envelopes:read");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "envelopes:read",
        "envelopes:write",
        "files:write",
        "webhooks:manage",
        "accounts:manage",
        "usage:read"
      })
  void scopeTheCreatorDoesNotHaveIsRefused(String scope) {
    RequestActor creator = organization("credentials:manage");

    assertThatExceptionOfType(ScopeNotGrantableException.class)
        .isThrownBy(
            () -> CredentialScopePolicy.grant(creator, List.of("credentials:manage", scope)))
        .satisfies(refusal -> {
          assertThat(refusal.status()).isEqualTo(ErrorStatus.FORBIDDEN);
          assertThat(refusal.code()).isEqualTo("scope_not_grantable");
          assertThat(refusal.fields()).isEmpty();
          assertThat(refusal.getMessage()).doesNotContain(scope);
        });
  }

  /** O nome certo com outra caixa, espaço ou curinga não é o escopo que quem cria tem. */
  @ParameterizedTest
  @ValueSource(strings = {"Envelopes:read", "envelopes:read ", "envelopes:*", "*", "", "admin"})
  void scopeOutsideTheListIsNeverGranted(String scope) {
    assertThatExceptionOfType(ScopeNotGrantableException.class)
        .isThrownBy(() ->
            CredentialScopePolicy.grant(organization(ALL.toArray(String[]::new)), List.of(scope)));
  }

  /** Vale também se o escopo chegasse ao ator, que é o que a autenticação impede. */
  @Test
  void organizationScopeIsNeverGrantedToAnAccountCredential() {
    for (RequestActor creator :
        List.of(
            account("credentials:manage"),
            account(ALL.toArray(String[]::new)),
            organizationActingForTheAccount(ALL.toArray(String[]::new)))) {
      assertThatExceptionOfType(DomainException.class)
          .isThrownBy(() ->
              CredentialScopePolicy.grant(
                  creator, List.of("credentials:manage", "accounts:manage")))
          .satisfies(refusal -> {
            assertThat(refusal.status()).isEqualTo(ErrorStatus.UNPROCESSABLE_CONTENT);
            assertThat(refusal.code()).isEqualTo("validation_failed");
            assertThat(refusal.fields())
                .containsExactly(new FieldViolation("scopes[1]", "invalid_format"));
          });
    }
  }

  /** Na rotação, os escopos pedidos são os da antiga: sai a mesma lista, ou nada. */
  @Test
  void everyKindOfCreatorGrantsWhatItHasAndNothingElse() {
    List<String> old = List.of("envelopes:read", "files:write");
    for (RequestActor creator :
        List.of(
            organization("credentials:manage", "envelopes:read", "files:write"),
            account("credentials:manage", "envelopes:read", "files:write"),
            organizationActingForTheAccount(
                "credentials:manage", "envelopes:read", "files:write"))) {
      assertThat(CredentialScopePolicy.grant(creator, old)).isEqualTo(old);
      assertThatExceptionOfType(ScopeNotGrantableException.class)
          .isThrownBy(
              () -> CredentialScopePolicy.grant(creator, List.of("files:write", "usage:read")));
    }
  }

  @Test
  void repeatedScopeIsGrantedOnceInTheOrderOfTheRequest() {
    assertThat(
            CredentialScopePolicy.grant(
                account("usage:read", "files:write"),
                List.of("usage:read", "files:write", "usage:read")))
        .containsExactly("usage:read", "files:write");
  }

  @Test
  void emptyListIsNotAGrant() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> CredentialScopePolicy.grant(account("usage:read"), List.of()));
  }
}
