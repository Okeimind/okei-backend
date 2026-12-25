package io.github.okeimind.iam;

import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorStatus;

/**
 * A credencial pediu para outra um escopo de API que ela mesma não tem. Sai com 403, e a mensagem
 * não diz qual escopo faltou.
 */
public final class ScopeNotGrantableException extends DomainException {

  private static final long serialVersionUID = 1L;

  static final String CODE = "scope_not_grantable";

  public ScopeNotGrantableException() {
    super(ErrorStatus.FORBIDDEN, CODE, "A credencial só concede escopos que ela mesma tem.");
  }
}
