package io.github.okeimind.shared;

import java.util.List;
import java.util.Objects;

/**
 * Erro dentro do {@link ErrorResponse}.
 *
 * @param code código estável, em snake_case; o cliente decide por ele
 * @param message texto para pessoas, em português; pode mudar entre versões
 * @param fields campos com problema; vazio quando o erro não é de um campo
 */
public record ErrorDetail(String code, String message, List<FieldViolation> fields) {

  public ErrorDetail {
    ErrorCodes.requireValid(code);
    Objects.requireNonNull(message, "message");
    fields = List.copyOf(fields);
  }
}
