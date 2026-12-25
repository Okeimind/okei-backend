package io.github.okeimind.iam;

import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorStatus;

/**
 * A credencial pediu para outra um prazo que passa do seu, ou nenhum prazo quando ela tem um. Sai
 * com 403, e a mensagem não diz qual é o prazo.
 */
public final class ExpiryNotGrantableException extends DomainException {

  private static final long serialVersionUID = 1L;

  static final String CODE = "expiry_not_grantable";

  public ExpiryNotGrantableException() {
    super(
        ErrorStatus.FORBIDDEN, CODE, "A credencial nova não pode durar mais do que a que a pede.");
  }
}
