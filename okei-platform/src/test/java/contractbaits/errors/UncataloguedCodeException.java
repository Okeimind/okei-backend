package contractbaits.errors;

import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorStatus;

/** Exceção-isca com um código que o catálogo do contrato não tem. */
public final class UncataloguedCodeException extends DomainException {

  private static final long serialVersionUID = 1L;

  /** Código de erro da API. */
  public static final String CODE = "uncatalogued_bait";

  public UncataloguedCodeException() {
    super(ErrorStatus.CONFLICT, CODE, "Isca.");
  }
}
