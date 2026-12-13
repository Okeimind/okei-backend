package io.github.okeimind.api.json;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.deser.DeserializationProblemHandler;

/**
 * Reúne os campos desconhecidos do corpo, em vez de parar no primeiro, e pula o valor deles sem
 * entregá-lo ao objeto. A recusa sai no fim da leitura, pelo {@link StrictBodyDeserializers}, com
 * todos os campos. Com {@code FAIL_ON_UNKNOWN_PROPERTIES} desligado, não reúne nada e deixa o
 * Jackson ignorar o campo.
 */
final class UnknownFieldCollector extends DeserializationProblemHandler {

  private static final Object KEY = UnknownFieldCollector.class;
  private static final Object OBJECTS = ObjectPaths.class;

  @Override
  public boolean handleUnknownProperty(
      DeserializationContext context,
      JsonParser parser,
      ValueDeserializer<?> deserializer,
      Object beanOrClass,
      String propertyName) {
    if (!context.isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)) {
      return false;
    }
    String object = objectPaths(context).peek();
    collected(context)
        .add(
            object == null
                ? FieldPaths.of(parser, propertyName)
                : object.isEmpty() ? propertyName : object + "." + propertyName);
    parser.skipChildren();
    return true;
  }

  /**
   * Caminhos dos objetos em leitura, do mais interno ao da raiz. O leitor de um record guarda os
   * campos desconhecidos e só os entrega ao fim do objeto, por um parser de reprodução que não
   * conhece a posição no corpo; por isso o caminho do objeto é anotado na entrada dele.
   */
  static Deque<String> objectPaths(DeserializationContext context) {
    Object existing = context.getAttribute(OBJECTS);
    if (existing instanceof ObjectPaths paths) {
      return paths.stack;
    }
    ObjectPaths paths = new ObjectPaths();
    context.setAttribute(OBJECTS, paths);
    return paths.stack;
  }

  private static final class ObjectPaths {
    private final Deque<String> stack = new ArrayDeque<>();
  }

  /** Campos desconhecidos reunidos nesta leitura, na ordem do corpo. */
  @SuppressWarnings("unchecked")
  static List<String> collected(DeserializationContext context) {
    Object existing = context.getAttribute(KEY);
    if (existing instanceof List<?> list) {
      return (List<String>) list;
    }
    List<String> fields = new ArrayList<>();
    context.setAttribute(KEY, fields);
    return fields;
  }
}
