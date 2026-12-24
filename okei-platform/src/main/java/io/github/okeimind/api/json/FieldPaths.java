package io.github.okeimind.api.json;

import org.jspecify.annotations.Nullable;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.TokenStreamContext;

/**
 * Caminho de um campo do corpo a partir da posição do parser: {@code nome}, {@code pai.nome} e
 * {@code lista[1].nome}. A chave de um mapa vem do cliente e não entra: o valor dela sai como
 * {@code mapa[]}. O nome só entra quando o {@link StrictParser} sabe que o tipo do objeto o
 * declara; num objeto sem nomes declarados, ou lido de um trecho guardado por outro parser, todo
 * nome é tratado como chave.
 */
final class FieldPaths {

  private static final String KEY = "[]";

  private FieldPaths() {}

  /**
   * Caminho do campo {@code name}, que o tipo do objeto não declara. Quando o valor do campo é
   * objeto ou lista, o parser já entrou nele, e o objeto do campo é o pai do contexto atual.
   */
  static String of(JsonParser parser, String name) {
    TokenStreamContext context = parser.streamReadContext();
    JsonToken token = parser.currentToken();
    if ((token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY)
        && context.getParent() != null) {
      context = context.getParent();
    }
    return child(pathOf(parser, context), name, true);
  }

  /** Caminho do nome de campo em que o parser está. */
  static String namePath(StrictParser parser) {
    TokenStreamContext context = parser.streamReadContext();
    return child(pathOf(parser, context), context.currentName(), parser.declaresNamesOf(context));
  }

  /**
   * Caminho do valor em que o parser está: o campo do objeto ({@code pai.nome}) ou o item da lista
   * ({@code lista[2]}); vazio para o valor da raiz.
   */
  static String valuePath(JsonParser parser) {
    TokenStreamContext context = parser.streamReadContext();
    JsonToken token = parser.currentToken();
    if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) {
      return pathOf(parser, context);
    }
    return context == null || context.inRoot() ? "" : valueIn(parser, context);
  }

  /** Caminho do objeto ou da lista {@code context}, vazio para o valor da raiz. */
  private static String pathOf(JsonParser parser, @Nullable TokenStreamContext context) {
    TokenStreamContext parent = context == null || context.inRoot() ? null : context.getParent();
    return parent == null || parent.inRoot() ? "" : valueIn(parser, parent);
  }

  /** Caminho do valor atual do objeto ou da lista {@code context}. */
  private static String valueIn(JsonParser parser, TokenStreamContext context) {
    String parent = pathOf(parser, context);
    if (context.inArray()) {
      return parent + "[" + context.getCurrentIndex() + "]";
    }
    return child(
        parent,
        context.currentName(),
        parser instanceof StrictParser strict && strict.declaresNamesOf(context));
  }

  private static String child(String parent, @Nullable String name, boolean declared) {
    if (!declared) {
      return parent + KEY;
    }
    return parent.isEmpty() ? String.valueOf(name) : parent + "." + name;
  }
}
