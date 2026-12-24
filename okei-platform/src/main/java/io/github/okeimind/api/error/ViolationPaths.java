package io.github.okeimind.api.error;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.ElementKind;
import jakarta.validation.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.validation.FieldError;

/**
 * Caminho de uma recusa da Bean Validation no DTO, em passos: a propriedade Java e o elemento de
 * lista ou de mapa. A chave de um mapa vem do cliente e não entra em passo nenhum. O {@link
 * JsonFieldNames} troca os nomes Java pelos do JSON.
 */
final class ViolationPaths {

  private static final Pattern STEP = Pattern.compile("\\[([0-9]{0,9})\\]|([^.\\[\\]]+)");

  private ViolationPaths() {}

  /** Um passo do caminho. */
  sealed interface Step {}

  /** Propriedade, pelo nome Java. */
  record Property(String name) implements Step {}

  /** Elemento de lista ou de array, com o índice, ou de mapa e conjunto, sem ele. */
  record Element(@Nullable Integer index) implements Step {}

  static List<Step> steps(FieldError error) {
    return error.contains(ConstraintViolation.class)
        ? steps(error.unwrap(ConstraintViolation.class).getPropertyPath())
        : parse(withoutKeys(error.getField()));
  }

  /** Passos pelos nós da violação. Nós de método, parâmetro e bean não entram. */
  static List<Step> steps(Path path) {
    List<Step> steps = new ArrayList<>();
    for (Path.Node node : path) {
      if (node.isInIterable()) {
        steps.add(new Element(node.getIndex()));
      }
      String name = node.getName();
      if (name != null && node.getKind() == ElementKind.PROPERTY && !name.startsWith("<")) {
        steps.add(new Property(name));
      }
    }
    return steps;
  }

  /**
   * Caminho Java da violação, como o {@code SpringValidatorAdapter} o monta, menos a chave:
   * elemento de lista pelo índice e elemento de mapa com {@code []}. Serve ao binding do Spring,
   * que lê o valor recusado por ele; a resposta usa os {@link #steps(Path)}.
   */
  static String of(Path path) {
    StringBuilder field = new StringBuilder();
    for (Step step : steps(path)) {
      switch (step) {
        case Element element when field.isEmpty() -> {
          // Elemento da raiz: o binding do Spring já é o do elemento.
        }
        case Element element -> append(field, element);
        case Property property -> append(field, property.name());
      }
    }
    return field.toString();
  }

  static void append(StringBuilder field, Element element) {
    field.append('[').append(element.index() == null ? "" : element.index()).append(']');
  }

  static void append(StringBuilder field, String name) {
    field.append(field.isEmpty() ? "" : ".").append(name);
  }

  private static List<Step> parse(String field) {
    List<Step> steps = new ArrayList<>();
    Matcher matcher = STEP.matcher(field);
    while (matcher.find()) {
      String index = matcher.group(1);
      if (matcher.group(2) != null) {
        steps.add(new Property(matcher.group(2)));
      } else {
        steps.add(new Element(index.isEmpty() ? null : Integer.valueOf(index)));
      }
    }
    return steps;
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
