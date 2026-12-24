package io.github.okeimind.api.error;

import io.github.okeimind.api.json.FieldNames;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ElementKind;
import jakarta.validation.Path;
import org.springframework.validation.FieldError;

/**
 * Nome do campo de uma recusa da Bean Validation, como sai em {@code fields}. A chave de um mapa
 * vem do cliente e nunca volta: o caminho guarda os nomes do DTO e o índice de lista, e a chave de
 * mapa vira {@code []} ({@code attrs[]}, {@code items[2].name}). O resultado passa pelo {@link
 * FieldNames}, com o teto de 64 caracteres e o alfabeto dele.
 */
final class ViolationPaths {

  private ViolationPaths() {}

  static String of(FieldError error) {
    if (error.contains(ConstraintViolation.class)) {
      return FieldNames.forResponse(of(error.unwrap(ConstraintViolation.class).getPropertyPath()));
    }
    return FieldNames.forResponse(withoutKeys(error.getField()));
  }

  /**
   * Caminho pelos nós da violação, como o {@code SpringValidatorAdapter} o monta, menos a chave:
   * propriedade pelo nome, elemento de lista ou de array pelo índice e elemento de mapa com {@code
   * []}. Nós de método, parâmetro e bean não entram.
   */
  static String of(Path path) {
    StringBuilder field = new StringBuilder();
    for (Path.Node node : path) {
      if (node.isInIterable() && !field.isEmpty()) {
        field.append('[');
        if (node.getIndex() != null) {
          field.append(node.getIndex());
        }
        field.append(']');
      }
      String name = node.getName();
      if (name != null && node.getKind() == ElementKind.PROPERTY && !name.startsWith("<")) {
        if (!field.isEmpty()) {
          field.append('.');
        }
        field.append(name);
      }
    }
    return field.toString();
  }

  /**
   * Caminho de um erro que não veio da Bean Validation (um {@code Validator} do Spring): tudo o que
   * fica entre colchetes e não é só dígitos é tirado, porque pode ser chave de mapa.
   */
  static String withoutKeys(String field) {
    int open = field.indexOf('[');
    if (open < 0) {
      return field;
    }
    int close = field.lastIndexOf(']');
    StringBuilder result = new StringBuilder(field.substring(0, open));
    String inner = close > open ? field.substring(open, close + 1) : field.substring(open);
    String rest = close > open ? field.substring(close + 1) : "";
    result.append(inner.matches("(\\[[0-9]+\\])+") ? inner : "[]");
    if (rest.matches("(\\.[A-Za-z_][A-Za-z0-9_]*)*")) {
      result.append(rest);
    }
    return result.toString();
  }
}
