package io.github.okeimind.idempotency.internal;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code request_sha256}: SHA-256 do pedido em forma canônica. Cobre o método, o modelo da rota, os
 * valores das variáveis de caminho, a consulta ordenada e o corpo.
 *
 * <p>O corpo JSON vira uma árvore e é escrito de novo com as propriedades em ordem e sem espaços,
 * de modo que a ordem dos campos e os espaços não mudam o hash. Números com fração são lidos como
 * decimal exato: {@code 1} e {@code 1.0} ficam diferentes, e o pedido sai como outro (422), que é o
 * lado seguro. Corpo que não é JSON entra como veio. Corpo ausente e corpo vazio são iguais.
 */
public final class RequestFingerprint {

  static final String DOMAIN = "okei/idempotency/request/v1";

  private static final JsonMapper JSON =
      JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

  private static final Comparator<String[]> PAIRS =
      Comparator.<String[], String>comparing(pair -> pair[0]).thenComparing(pair -> pair[1]);

  private RequestFingerprint() {}

  /**
   * @param method método HTTP
   * @param route modelo da rota
   * @param pathVariables variáveis de caminho já decodificadas
   * @param rawQuery query string como chegou, ou nulo
   * @param body bytes do corpo, ou nulo quando não houve corpo
   */
  public static byte[] sha256(
      String method,
      String route,
      Map<String, String> pathVariables,
      @Nullable String rawQuery,
      byte @Nullable [] body) {
    MessageDigest digest = Digests.sha256();
    Digests.update(digest, DOMAIN);
    Digests.update(digest, method);
    Digests.update(digest, route);
    Map<String, String> variables = new TreeMap<>(pathVariables);
    Digests.update(digest, Integer.toString(variables.size()));
    variables.forEach((name, value) -> {
      Digests.update(digest, name);
      Digests.update(digest, value);
    });
    List<String[]> query = queryPairs(rawQuery);
    Digests.update(digest, Integer.toString(query.size()));
    for (String[] pair : query) {
      Digests.update(digest, pair[0]);
      Digests.update(digest, pair[1]);
    }
    updateBody(digest, body);
    return digest.digest();
  }

  /** Pares da consulta, decodificados e ordenados por nome e valor, com as repetições. */
  static List<String[]> queryPairs(@Nullable String rawQuery) {
    List<String[]> pairs = new ArrayList<>();
    if (rawQuery == null || rawQuery.isEmpty()) {
      return pairs;
    }
    for (String part : rawQuery.split("&", -1)) {
      if (part.isEmpty()) {
        continue;
      }
      int equals = part.indexOf('=');
      String name = equals < 0 ? part : part.substring(0, equals);
      String value = equals < 0 ? "" : part.substring(equals + 1);
      pairs.add(new String[] {decode(name), decode(value)});
    }
    pairs.sort(PAIRS);
    return pairs;
  }

  private static String decode(String text) {
    try {
      return URLDecoder.decode(text, StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      // Percent-encoding inválido entra como veio: o pedido continua distinto dos outros.
      return text;
    }
  }

  private static void updateBody(MessageDigest digest, byte @Nullable [] body) {
    if (body == null || body.length == 0) {
      Digests.update(digest, "absent");
      return;
    }
    JsonNode tree;
    try {
      tree = JSON.readTree(body);
    } catch (JacksonException e) {
      Digests.update(digest, "raw");
      Digests.update(digest, body);
      return;
    }
    if (tree == null || tree.isMissingNode()) {
      Digests.update(digest, "absent");
      return;
    }
    StringBuilder canonical = new StringBuilder();
    canonical(tree, canonical);
    Digests.update(digest, "json");
    Digests.update(digest, canonical.toString());
  }

  /** Escreve a árvore com as propriedades em ordem e sem espaços. */
  static String canonical(JsonNode node) {
    StringBuilder out = new StringBuilder();
    canonical(node, out);
    return out.toString();
  }

  private static void canonical(JsonNode node, StringBuilder out) {
    if (node.isObject()) {
      out.append('{');
      boolean first = true;
      for (Map.Entry<String, JsonNode> property : sortedProperties(node).entrySet()) {
        if (!first) {
          out.append(',');
        }
        first = false;
        out.append(JSON.writeValueAsString(property.getKey())).append(':');
        canonical(property.getValue(), out);
      }
      out.append('}');
    } else if (node.isArray()) {
      out.append('[');
      boolean first = true;
      for (JsonNode item : node.values()) {
        if (!first) {
          out.append(',');
        }
        first = false;
        canonical(item, out);
      }
      out.append(']');
    } else {
      out.append(JSON.writeValueAsString(node));
    }
  }

  private static Map<String, JsonNode> sortedProperties(JsonNode node) {
    Map<String, JsonNode> map = new TreeMap<>();
    for (Map.Entry<String, JsonNode> entry : node.properties()) {
      map.put(entry.getKey(), entry.getValue());
    }
    return map;
  }
}
