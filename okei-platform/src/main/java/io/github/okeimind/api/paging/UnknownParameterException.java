package io.github.okeimind.api.paging;

import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorStatus;
import io.github.okeimind.shared.FieldViolation;
import java.util.List;

/**
 * Parâmetro de consulta que a listagem não declara: 400 {@code unknown_parameter}, com um item em
 * {@code fields} por parâmetro desconhecido, até {@link #MAX_FIELDS}, com o motivo {@code
 * unknown_parameter}. O nome passa pela regra de {@link ParameterNames}; o valor nunca entra.
 */
public final class UnknownParameterException extends DomainException {

  private static final long serialVersionUID = 1L;

  public static final String CODE = "unknown_parameter";

  /** Itens em {@code fields}: os primeiros parâmetros desconhecidos, na ordem da consulta. */
  public static final int MAX_FIELDS = 10;

  static final String MESSAGE = "Parâmetro de consulta desconhecido.";

  UnknownParameterException(List<FieldViolation> fields) {
    super(ErrorStatus.BAD_REQUEST, CODE, MESSAGE, limited(fields), null);
  }

  private static List<FieldViolation> limited(List<FieldViolation> fields) {
    if (fields.isEmpty()) {
      throw new IllegalArgumentException("at least one unknown parameter");
    }
    return fields.size() <= MAX_FIELDS ? fields : fields.subList(0, MAX_FIELDS);
  }

  @Override
  public synchronized Throwable fillInStackTrace() {
    return this;
  }
}
