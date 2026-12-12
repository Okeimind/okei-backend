package io.github.okeimind.shared;

/**
 * Campo com problema num erro de validação.
 *
 * @param field caminho do campo no corpo ou nome do parâmetro, por exemplo {@code signers[1]}
 * @param reason motivo estável, em snake_case, por exemplo {@code email_or_phone_required}
 */
public record FieldViolation(String field, String reason) {

  public FieldViolation {
    if (field.isBlank()) {
      throw new IllegalArgumentException("field must not be blank");
    }
    ErrorCodes.requireValid(reason);
  }
}
