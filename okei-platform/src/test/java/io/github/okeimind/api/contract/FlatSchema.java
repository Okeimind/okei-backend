package io.github.okeimind.api.contract;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Um esquema com o {@code allOf} juntado a ele, quando o resultado aceita exatamente os mesmos
 * valores: {@code allOf: [A, B]} e A e B escritos num esquema só são o mesmo contrato. Se dois
 * trechos dizem coisas diferentes sobre o mesmo campo, o {@code allOf} fica como está.
 *
 * @param members os trechos juntados, para achar os componentes de onde vieram
 */
record FlatSchema(JsonNode schema, List<JsonNode> members) {

  private static final String ALL_OF = "allOf";

  /** Só texto: um trecho pode dizer outro sem mudar o que é aceito. */
  private static final Set<String> TEXT =
      Set.of("title", "description", "example", "examples", "$comment", "deprecated");

  static FlatSchema of(JsonNode schema) {
    List<JsonNode> members = new ArrayList<>();
    if (!(schema.path(ALL_OF) instanceof ArrayNode parts) || parts.isEmpty()) {
      return new FlatSchema(schema, members);
    }
    ObjectNode flat = JsonNodeFactory.instance.objectNode();
    schema.properties().stream()
        .filter(entry -> !entry.getKey().equals(ALL_OF))
        .forEach(entry -> flat.set(entry.getKey(), entry.getValue()));
    List<JsonNode> pieces = new ArrayList<>();
    pieces.add(flat.deepCopy());
    for (JsonNode part : parts) {
      FlatSchema inner = of(part);
      if (!inner.schema().isObject() || inner.schema().has(ALL_OF)) {
        return new FlatSchema(schema, List.of());
      }
      pieces.add(inner.schema());
      members.add(part);
      members.addAll(inner.members());
      if (!merge(flat, inner.schema())) {
        return new FlatSchema(schema, List.of());
      }
    }
    return closesTheOthers(pieces)
        ? new FlatSchema(schema, List.of())
        : new FlatSchema(flat, members);
  }

  /**
   * Se um trecho fecha o objeto sem conhecer os campos de outro. O {@code unevaluatedProperties} de
   * fora, o primeiro trecho, conhece os campos de dentro do {@code allOf}.
   */
  private static boolean closesTheOthers(List<JsonNode> pieces) {
    for (int i = 0; i < pieces.size(); i++) {
      JsonNode piece = pieces.get(i);
      boolean closes =
          piece.has("additionalProperties") || (i > 0 && piece.has("unevaluatedProperties"));
      if (closes
          && pieces.stream()
              .anyMatch(other ->
                  other != piece && (other.has("properties") || other.has("patternProperties")))) {
        return true;
      }
    }
    return false;
  }

  private static boolean merge(ObjectNode flat, JsonNode part) {
    for (Map.Entry<String, JsonNode> entry : part.properties()) {
      String key = entry.getKey();
      JsonNode current = flat.get(key);
      if (current == null) {
        flat.set(key, entry.getValue());
      } else if (key.equals("required")) {
        ArrayNode required = JsonNodeFactory.instance.arrayNode();
        current.forEach(required::add);
        entry.getValue().forEach(required::add);
        flat.set(key, required);
      } else if (key.equals("properties")) {
        ObjectNode properties = JsonNodeFactory.instance.objectNode();
        current.properties().forEach(field -> properties.set(field.getKey(), field.getValue()));
        for (Map.Entry<String, JsonNode> field : entry.getValue().properties()) {
          if (properties.has(field.getKey())
              && !properties.get(field.getKey()).equals(field.getValue())) {
            return false;
          }
          properties.set(field.getKey(), field.getValue());
        }
        flat.set(key, properties);
      } else if (!TEXT.contains(key) && !current.equals(entry.getValue())) {
        return false;
      }
    }
    return true;
  }

  /** Se nenhum valor aceito por um membro pode ser aceito por outro da lista. */
  static boolean distinctFromTheOthers(JsonNode member, JsonNode list) {
    for (JsonNode other : list) {
      if (other != member && !distinct(of(member).schema(), of(other).schema())) {
        return false;
      }
    }
    return true;
  }

  /** Tipos sem valor em comum, ou objetos que exigem o mesmo campo com valores fixos diferentes. */
  private static boolean distinct(JsonNode first, JsonNode second) {
    Set<String> types = types(first);
    Set<String> others = types(second);
    if (!types.isEmpty() && !others.isEmpty() && types.stream().noneMatch(others::contains)) {
      return true;
    }
    if (!types.equals(Set.of("object")) || !others.equals(types)) {
      return false;
    }
    return first.path("properties").propertyNames().stream()
        .filter(name -> requires(first, name) && requires(second, name))
        .anyMatch(name -> {
          Set<JsonNode> values = values(first.path("properties").path(name));
          Set<JsonNode> otherValues = values(second.path("properties").path(name));
          return !values.isEmpty()
              && !otherValues.isEmpty()
              && values.stream().noneMatch(otherValues::contains);
        });
  }

  /** Todo inteiro também é {@code number}. */
  private static Set<String> types(JsonNode schema) {
    Set<String> types = new LinkedHashSet<>();
    JsonNode type = schema.path("type");
    if (type.isString()) {
      types.add(type.asString());
    }
    type.forEach(item -> types.add(item.asString("")));
    if (types.contains("number")) {
      types.add("integer");
    }
    return types;
  }

  private static boolean requires(JsonNode schema, String name) {
    for (JsonNode required : schema.path("required")) {
      if (required.asString("").equals(name)) {
        return true;
      }
    }
    return false;
  }

  private static Set<JsonNode> values(JsonNode schema) {
    Set<JsonNode> values = new LinkedHashSet<>();
    if (schema.has("const")) {
      values.add(schema.get("const"));
    } else {
      schema.path("enum").forEach(values::add);
    }
    return values;
  }
}
