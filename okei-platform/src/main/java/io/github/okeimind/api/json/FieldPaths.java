package io.github.okeimind.api.json;

import java.util.ArrayDeque;
import java.util.Deque;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.TokenStreamContext;

/**
 * Caminho de um campo do corpo a partir da posição do parser: {@code nome}, {@code pai.nome} e
 * {@code lista[1].nome}.
 */
final class FieldPaths {

  private FieldPaths() {}

  /**
   * Caminho do campo {@code name} do objeto em que o parser está. Quando o valor do campo é objeto
   * ou lista, o parser já entrou nele, e o objeto do campo é o pai do contexto atual.
   */
  static String of(JsonParser parser, String name) {
    TokenStreamContext context = parser.streamReadContext();
    JsonToken token = parser.currentToken();
    if ((token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY)
        && context.getParent() != null) {
      context = context.getParent();
    }
    String parent = pathOf(context);
    return parent.isEmpty() ? name : parent + "." + name;
  }

  /**
   * Caminho do objeto em que o parser está, no início dele ({@code START_OBJECT}) ou num nome de
   * campo dele; vazio para o objeto da raiz.
   */
  static String objectPath(JsonParser parser) {
    return pathOf(parser.streamReadContext());
  }

  /**
   * Caminho do valor em que o parser está: o campo do objeto ({@code pai.nome}) ou o item da lista
   * ({@code lista[2]}); vazio para o valor da raiz.
   */
  static String valuePath(JsonParser parser) {
    TokenStreamContext context = parser.streamReadContext();
    JsonToken token = parser.currentToken();
    if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) {
      return pathOf(context);
    }
    if (context == null || context.inRoot()) {
      return "";
    }
    String parent = pathOf(context);
    if (context.inArray()) {
      return parent + "[" + context.getCurrentIndex() + "]";
    }
    String name = context.currentName();
    String child = name == null ? "" : name;
    return parent.isEmpty() ? child : parent + "." + child;
  }

  /** Caminho do objeto ou da lista {@code context}, vazio para o valor da raiz. */
  private static String pathOf(TokenStreamContext context) {
    Deque<String> parts = new ArrayDeque<>();
    TokenStreamContext current = context;
    while (current != null && !current.inRoot()) {
      TokenStreamContext parent = current.getParent();
      if (parent == null || parent.inRoot()) {
        break;
      }
      if (parent.inArray()) {
        parts.push("[" + parent.getCurrentIndex() + "]");
      } else {
        String name = parent.currentName();
        parts.push("." + (name == null ? "" : name));
      }
      current = parent;
    }
    String path = String.join("", parts);
    return path.startsWith(".") ? path.substring(1) : path;
  }
}
