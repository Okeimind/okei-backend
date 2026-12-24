package io.github.okeimind.api.error;

import io.github.okeimind.shared.ErrorCodes;
import java.lang.annotation.Annotation;

/**
 * Motivo próprio de uma regra de campo de uma operação, como {@code email_or_phone_required}. O
 * módulo dono da regra o declara como bean, e ele entra na tabela do {@link FieldReasons}; a
 * operação o descreve no contrato.
 *
 * @param rule nome da classe da anotação de restrição, ou o código que um {@code Validator} do
 *     Spring passa ao recusar o campo
 * @param reason motivo que sai na resposta, em snake_case
 */
public record OwnReason(String rule, String reason) {

  public OwnReason {
    ErrorCodes.requireValid(reason);
    if (FieldReasons.ORDER.contains(reason)) {
      throw new IllegalArgumentException("own reason repeats a common one: " + reason);
    }
  }

  /** Motivo de uma anotação de restrição própria. */
  public static OwnReason of(Class<? extends Annotation> constraint, String reason) {
    return new OwnReason(constraint.getName(), reason);
  }

  /** Motivo de um código dado por um {@code Validator} do Spring. */
  public static OwnReason ofCode(String code, String reason) {
    return new OwnReason(code, reason);
  }
}
