package io.github.okeimind.shared;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Erro dentro do {@link ErrorResponse}.
 *
 * @param code código estável, em snake_case; o cliente decide por ele
 * @param message texto para pessoas, em português; pode mudar entre versões
 * @param fields campos com problema; vazio quando o erro não é de um campo
 * @param fieldsTruncated {@code true} quando a lista {@code fields} foi cortada no teto de itens;
 *     nulo, e ausente no JSON, quando não houve corte
 */
public record ErrorDetail(
    String code,
    String message,
    List<FieldViolation> fields,
    @JsonProperty("fields_truncated") @JsonInclude(JsonInclude.Include.NON_NULL)
        @Nullable Boolean fieldsTruncated) {

  public ErrorDetail {
    ErrorCodes.requireValid(code);
    Objects.requireNonNull(message, "message");
    fields = List.copyOf(fields);
    if (Boolean.FALSE.equals(fieldsTruncated)) {
      fieldsTruncated = null;
    }
  }

  /** Erro com a lista {@code fields} inteira, sem corte. */
  public ErrorDetail(String code, String message, List<FieldViolation> fields) {
    this(code, message, fields, null);
  }
}
