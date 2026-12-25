package io.github.okeimind.iam.internal;

import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.iam.ScopeNotGrantableException;
import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorCodes;
import io.github.okeimind.shared.ErrorStatus;
import io.github.okeimind.shared.FieldViolation;
import io.github.okeimind.tenancy.TenantScope;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Escopos de API que uma credencial pode dar a outra, na criação e na rotação: só os que ela mesma
 * tem.
 *
 * <p>A credencial nova é da conta quando a requisição roda no escopo de uma conta, e da organização
 * quando roda no da organização. O escopo que só vale na organização é recusado na credencial de
 * conta antes da comparação com quem cria, e o banco o recusa de novo.
 */
final class CredentialScopePolicy {

  private static final String FIELD = "scopes";
  private static final String NOT_FOR_ACCOUNTS = "invalid_format";

  private CredentialScopePolicy() {}

  /**
   * Os escopos a gravar, sem repetição e na ordem do pedido.
   *
   * @param creator quem pede, com os escopos que a autenticação leu do banco
   * @param requested escopos pedidos ou, na rotação, os da credencial antiga
   * @throws DomainException 422, com o índice em {@code scopes}, se o escopo só vale na organização
   *     e a credencial é de conta
   * @throws ScopeNotGrantableException 403, se quem cria não tem algum dos escopos
   */
  static List<String> grant(RequestActor creator, List<String> requested) {
    if (requested.isEmpty()) {
      throw new IllegalArgumentException("a credential needs at least one scope");
    }
    if (creator.scope().level() != TenantScope.Level.ORG) {
      refuseOrganizationScopes(requested);
    }
    if (!creator.apiScopes().containsAll(requested)) {
      throw new ScopeNotGrantableException();
    }
    return List.copyOf(new LinkedHashSet<>(requested));
  }

  private static void refuseOrganizationScopes(List<String> requested) {
    List<FieldViolation> violations = new ArrayList<>();
    for (int index = 0; index < requested.size(); index++) {
      if (KeyAuthenticator.ORGANIZATION_ONLY_SCOPES.contains(requested.get(index))) {
        violations.add(new FieldViolation(FIELD + "[" + index + "]", NOT_FOR_ACCOUNTS));
      }
    }
    if (!violations.isEmpty()) {
      throw new DomainException(
          ErrorStatus.UNPROCESSABLE_CONTENT,
          ErrorCodes.VALIDATION_FAILED,
          "Um ou mais campos são inválidos.",
          violations,
          null);
    }
  }
}
