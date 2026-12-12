package io.github.okeimind.spikes.s2.jcs;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Lê texto JSON para os valores aceitos por {@link Jcs}.
 *
 * <p>Todo número JSON é tratado como double IEEE 754, como na RFC 8785: um inteiro até 2^53 - 1 em
 * módulo vira {@link Long}, e os demais números viram o {@link Double} mais próximo. Nome de
 * propriedade repetido é recusado.
 */
public final class JsonText {

  private static final JsonMapper MAPPER =
      JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
  private static final BigInteger MAX_SAFE = BigInteger.valueOf(Jcs.MAX_SAFE_INTEGER);

  private JsonText() {}

  public static @Nullable Object parse(String json) {
    return toValue(MAPPER.readTree(json));
  }

  /** Lê um objeto JSON. */
  @SuppressWarnings("unchecked")
  public static Map<String, @Nullable Object> parseObject(String json) {
    Object value = parse(json);
    if (!(value instanceof Map<?, ?> map)) {
      throw new IllegalArgumentException("expected a JSON object");
    }
    return (Map<String, @Nullable Object>) map;
  }

  private static @Nullable Object toValue(JsonNode node) {
    if (node.isObject()) {
      Map<String, @Nullable Object> map = new LinkedHashMap<>();
      for (Map.Entry<String, JsonNode> property : node.properties()) {
        map.put(property.getKey(), toValue(property.getValue()));
      }
      return Collections.unmodifiableMap(map);
    }
    if (node.isArray()) {
      List<@Nullable Object> list = new ArrayList<>(node.size());
      for (JsonNode element : node) {
        list.add(toValue(element));
      }
      return Collections.unmodifiableList(list);
    }
    if (node.isString()) {
      return node.stringValue();
    }
    if (node.isBoolean()) {
      return node.booleanValue();
    }
    if (node.isNull()) {
      return null;
    }
    if (node.isIntegralNumber()) {
      BigInteger integer = node.bigIntegerValue();
      return integer.abs().compareTo(MAX_SAFE) <= 0 ? integer.longValue() : integer.doubleValue();
    }
    if (node.isNumber()) {
      return node.doubleValue();
    }
    throw new IllegalArgumentException("unsupported JSON node: " + node.getNodeType());
  }
}
