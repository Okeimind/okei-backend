package io.github.okeimind.api.contract;

import io.github.okeimind.api.contract.OpenApiContract.Operation;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiPredicate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.MissingNode;

/**
 * As mudanças incompatíveis entre a versão de referência e o contrato atual, do ponto de vista de
 * quem já integra: o que ele manda continua aceito e o que ele lê continua vindo. Na requisição, o
 * contrato só pode ficar mais frouxo; na resposta, só pode prometer mais.
 *
 * <p>A comparação é por estrutura e recusa por padrão: a diferença num campo que nenhuma regra
 * daqui conhece é incompatível, e a mensagem diz isso. Texto e exemplo não contam.
 */
final class ContractCompatibility {

  /**
   * Uma mudança incompatível.
   *
   * @param operation a operação afetada, vazia quando a mudança vale para o contrato inteiro
   * @param names o {@code operationId} e o componente em que a mudança está, para o changelog
   * @param change onde e o que mudou
   */
  record Break(String operation, Set<String> names, String change) {
    @Override
    public String toString() {
      return operation.isEmpty() ? change : operation + ": " + change;
    }
  }

  /** De que lado o esquema está: o cliente manda ou o cliente lê. */
  private enum Side {
    REQUEST,
    RESPONSE
  }

  /** Onde a comparação está: o componente mais próximo, ou nenhum, e o caminho a partir dele. */
  private record Place(Set<String> components, String path) {
    Place at(String step) {
      return new Place(components, path + step);
    }
  }

  private static final Set<String> TEXT =
      Set.of("summary", "description", "example", "examples", "externalDocs", "deprecated", "tags");

  /** Além do texto, marcas do contrato que o integrador não usa e o catálogo, conferido à parte. */
  private static final Set<String> SCHEMA_TEXT =
      Set.of("title", "$comment", "x-resource", ErrorCatalog.KEY);

  private static final Set<String> LOWER_BOUNDS =
      Set.of("minLength", "minimum", "exclusiveMinimum", "minItems", "minProperties");
  private static final Set<String> UPPER_BOUNDS =
      Set.of("maxLength", "maximum", "exclusiveMaximum", "maxItems", "maxProperties");

  /** A forma de autenticar que não exige nada: com ela, a operação é pública. */
  private static final JsonNode NO_CREDENTIAL = JsonNodeFactory.instance.objectNode();

  private final ResolvedContract before;
  private final ResolvedContract after;
  private Set<Break> breaks = new LinkedHashSet<>();

  /** A operação em comparação: como ela aparece na mensagem e os nomes dela nos dois lados. */
  private String operation = "";

  private Set<String> operationNames = Set.of();

  private ContractCompatibility(ResolvedContract before, ResolvedContract after) {
    this.before = before;
    this.after = after;
  }

  static List<Break> breaks(ResolvedContract before, ResolvedContract after) {
    ContractCompatibility comparison = new ContractCompatibility(before, after);
    comparison.compare();
    return List.copyOf(comparison.breaks);
  }

  private void compare() {
    document();
    errorCatalog();
    Map<String, Operation> current = after.operations();
    before
        .operations()
        .forEach((route, old) -> {
          operation = old.toString();
          operationNames = Set.of(old.operationId());
          Operation now = current.get(route);
          if (now == null) {
            report(new Place(Set.of(), "the operation"), "removed");
          } else {
            operationNames = union(operationNames, Set.of(now.operationId()));
            operation(old, now);
          }
        });
  }

  // Documento

  private void document() {
    Set<String> free = Set.of("openapi", "info", "tags", "externalDocs", "paths", "components");
    for (String key : keys(before.root(), after.root())) {
      JsonNode old = at(before.root(), key);
      JsonNode now = at(after.root(), key);
      if (key.equals("servers")) {
        if (!column(old, "url").equals(column(now, "url"))) {
          reportNamed(Set.of(key), "servers changed");
        }
      } else if (!free.contains(key) && !key.equals("security") && !old.equals(now)) {
        reportNamed(Set.of(key), key + " changed, and no rule covers it");
      }
    }
    JsonNode schemes = before.root().path("components").path("securitySchemes");
    for (Map.Entry<String, JsonNode> scheme : schemes.properties()) {
      JsonNode now = after.root().path("components").path("securitySchemes").path(scheme.getKey());
      if (!sameWithoutText(scheme.getValue(), now)) {
        reportNamed(
            Set.of(scheme.getKey()),
            "the security scheme "
                + scheme.getKey()
                + (now.isMissingNode() ? " removed" : " changed"));
      }
    }
  }

  private void errorCatalog() {
    List<ErrorCatalog.Entry> current = ErrorCatalog.entries(after.root());
    for (ErrorCatalog.Entry old : ErrorCatalog.entries(before.root())) {
      if (current.stream()
          .noneMatch(now -> now.code().equals(old.code()) && now.status() == old.status())) {
        reportNamed(
            Set.of("Error"),
            "the error code " + old.code() + " with status " + old.status() + " left the catalog");
      }
    }
  }

  // Operação

  private void operation(Operation old, Operation now) {
    Place place = new Place(Set.of(), "");
    for (String key : keys(old.node(), now.node())) {
      JsonNode oldValue = at(old.node(), key);
      JsonNode newValue = at(now.node(), key);
      switch (key) {
        case "parameters", "security" -> {
          // conferidos abaixo, com o que o caminho e o documento declaram
        }
        case "requestBody" -> requestBody(oldValue, newValue, place);
        case "responses" -> responses(oldValue, newValue, place);
        case "x-scopes" -> scopes(oldValue, newValue, place);
        case "x-target-account" -> {
          if (!newValue.isMissingNode() && !newValue.equals(oldValue)) {
            report(place.at(key), "added or changed");
          }
        }
        case "x-availability" -> {
          if (now.planned() && !old.planned()) {
            report(place.at(key), "went back to planned");
          }
        }
        default -> {
          if (!key.startsWith("x-") || !oldValue.isMissingNode()) {
            unknown(TEXT, key, oldValue, newValue, place);
          }
        }
      }
    }
    for (String key : keys(old.pathItem(), now.pathItem())) {
      if (!key.equals("parameters") && !OpenApiContract.METHODS.contains(key)) {
        unknown(TEXT, key, at(old.pathItem(), key), at(now.pathItem(), key), place);
      }
    }
    JsonNode oldSecurity = old.node().path("security");
    JsonNode newSecurity = now.node().path("security");
    Set<JsonNode> accepted =
        alternatives(newSecurity.isMissingNode() ? after.root().path("security") : newSecurity);
    Set<JsonNode> known =
        alternatives(oldSecurity.isMissingNode() ? before.root().path("security") : oldSecurity);
    if (!accepted.containsAll(known)) {
      report(place.at("security"), "changed");
    } else if (accepted.contains(NO_CREDENTIAL) && !known.contains(NO_CREDENTIAL)) {
      report(place.at("security"), "now accepts a request without a credential");
    }
    parameters(old, now, place);
  }

  /**
   * As formas de autenticar, cada uma suficiente. A lista vazia é a operação sem autenticação, o
   * mesmo que a forma sem exigência ({@code {}}).
   */
  private static Set<JsonNode> alternatives(JsonNode security) {
    Set<JsonNode> alternatives = new LinkedHashSet<>();
    security.forEach(alternatives::add);
    if (alternatives.isEmpty()) {
      alternatives.add(NO_CREDENTIAL);
    }
    return alternatives;
  }

  private void scopes(JsonNode old, JsonNode now, Place place) {
    Set<String> added = texts(now);
    added.removeAll(texts(old));
    if (!added.isEmpty()) {
      report(place.at("x-scopes"), "requires " + String.join(", ", added));
    }
  }

  private void parameters(Operation old, Operation now, Place place) {
    Map<String, JsonNode> before = parameters(old);
    Map<String, JsonNode> after = parameters(now);
    for (String key : union(before.keySet(), after.keySet())) {
      Place at = place.at("the parameter " + key);
      JsonNode oldNode = before.get(key);
      JsonNode newNode = after.get(key);
      if (newNode == null) {
        report(at, "removed");
      } else if (oldNode == null) {
        if (isTrue(newNode, "required")) {
          report(at, "added as required");
        }
      } else {
        at = enter(oldNode, newNode, at);
        if (isTrue(newNode, "required") && !isTrue(oldNode, "required")) {
          report(at, "became required");
        }
        for (String field : keys(oldNode, newNode)) {
          switch (field) {
            case "name", "in", "required" -> {
              // o nome e o lugar são a chave; o obrigatório foi conferido acima
            }
            case "schema" ->
                schema(Side.REQUEST, at(oldNode, field), at(newNode, field), at.at(" schema"));
            default -> unknown(TEXT, field, at(oldNode, field), at(newNode, field), at.at(" "));
          }
        }
      }
    }
  }

  /** Os parâmetros por lugar e nome; o da operação vale no lugar do igual declarado no caminho. */
  private static Map<String, JsonNode> parameters(Operation operation) {
    Map<String, JsonNode> parameters = new LinkedHashMap<>();
    for (JsonNode parameter : operation.parameters()) {
      String place = parameter.path("in").asString("");
      String name = parameter.path("name").asString("");
      parameters.put(
          place + " " + (place.equals("header") ? name.toLowerCase(Locale.ROOT) : name), parameter);
    }
    return parameters;
  }

  private void requestBody(JsonNode old, JsonNode now, Place outer) {
    Place place = outer.at("the request body");
    if (now.isMissingNode()) {
      report(place, "removed");
      return;
    }
    if (isTrue(now, "required") && !isTrue(old, "required")) {
      report(place, "became required");
    }
    if (old.isMissingNode()) {
      return;
    }
    place = enter(old, now, place);
    for (String key : keys(old, now)) {
      if (key.equals("content")) {
        content(Side.REQUEST, at(old, key), at(now, key), place);
      } else if (!key.equals("required")) {
        unknown(TEXT, key, at(old, key), at(now, key), place.at(" "));
      }
    }
  }

  private void responses(JsonNode old, JsonNode now, Place outer) {
    for (String status : keys(old, now)) {
      Place place = outer.at("the response " + status);
      boolean success = status.startsWith("2") || status.startsWith("3");
      if (now.path(status).isMissingNode()) {
        report(place, "removed");
      } else if (old.path(status).isMissingNode()) {
        if (success) {
          report(place, "added to the success statuses");
        }
      } else {
        response(old.path(status), now.path(status), place);
      }
    }
  }

  private void response(JsonNode old, JsonNode now, Place outer) {
    Place place = enter(old, now, outer);
    for (String key : keys(old, now)) {
      switch (key) {
        case "headers" -> headers(at(old, key), at(now, key), place);
        case "content" -> content(Side.RESPONSE, at(old, key), at(now, key), place);
        default -> unknown(TEXT, key, at(old, key), at(now, key), place.at(" "));
      }
    }
  }

  private void headers(JsonNode old, JsonNode now, Place outer) {
    Map<String, JsonNode> current = new LinkedHashMap<>();
    now.properties()
        .forEach(entry -> current.put(entry.getKey().toLowerCase(Locale.ROOT), entry.getValue()));
    for (Map.Entry<String, JsonNode> entry : old.properties()) {
      Place place = outer.at(" header " + entry.getKey());
      JsonNode oldHeader = entry.getValue();
      JsonNode header = current.get(entry.getKey().toLowerCase(Locale.ROOT));
      if (header == null) {
        report(place, "removed");
        continue;
      }
      place = enter(oldHeader, header, place);
      if (isTrue(oldHeader, "required") && !isTrue(header, "required")) {
        report(place, "is no longer required");
      }
      for (String key : keys(oldHeader, header)) {
        if (key.equals("schema")) {
          schema(Side.RESPONSE, at(oldHeader, key), at(header, key), place.at(" schema"));
        } else if (!key.equals("required")) {
          unknown(TEXT, key, at(oldHeader, key), at(header, key), place.at(" "));
        }
      }
    }
  }

  private void content(Side side, JsonNode old, JsonNode now, Place outer) {
    for (Map.Entry<String, JsonNode> entry : old.properties()) {
      Place place = outer.at(" " + entry.getKey());
      JsonNode media = now.path(entry.getKey());
      if (media.isMissingNode()) {
        report(place, "removed");
        continue;
      }
      for (String key : keys(entry.getValue(), media)) {
        if (key.equals("schema")) {
          schema(side, at(entry.getValue(), key), at(media, key), place.at(" body"));
        } else {
          unknown(TEXT, key, at(entry.getValue(), key), at(media, key), place.at(" "));
        }
      }
    }
  }

  // Esquema

  private void schema(Side side, JsonNode old, JsonNode now, Place outer) {
    if (old.equals(now)) {
      return;
    }
    Place place = enter(old, now, outer);
    if (!old.isObject() || !now.isObject()) {
      report(place, "changed, and no rule covers it");
      return;
    }
    FlatSchema flatOld = FlatSchema.of(old);
    FlatSchema flatNew = FlatSchema.of(now);
    compareFlat(side, flatOld.schema(), flatNew.schema(), merged(place, flatOld, flatNew));
  }

  /** Os componentes juntados pelo {@code allOf} também dão nome à mudança. */
  private Place merged(Place place, FlatSchema old, FlatSchema now) {
    Set<String> names = new LinkedHashSet<>(place.components());
    old.members().forEach(member -> before.component(member).ifPresent(names::add));
    now.members().forEach(member -> after.component(member).ifPresent(names::add));
    return new Place(names, place.path());
  }

  private void compareFlat(Side side, JsonNode old, JsonNode now, Place place) {
    types(side, texts(old.path("type")), texts(now.path("type")), place);
    values(side, old, now, place);
    required(side, old, now, place);
    for (String key : keys(old, now)) {
      keyword(side, key, at(old, key), at(now, key), place);
    }
  }

  private void keyword(Side side, String key, JsonNode old, JsonNode now, Place place) {
    if (old.equals(now)) {
      return;
    }
    if (LOWER_BOUNDS.contains(key)) {
      bound(side, key, old, now, place, (first, second) -> number(second) > number(first));
      return;
    }
    if (UPPER_BOUNDS.contains(key)) {
      bound(side, key, old, now, place, (first, second) -> number(second) < number(first));
      return;
    }
    switch (key) {
      case "type", "enum", "const", "required" -> {
        // conferidos no esquema inteiro
      }
      case "default" -> report(place.at(" default"), "changed");
      case "format" -> {
        if (side == Side.RESPONSE || !now.isMissingNode()) {
          report(place.at(" format"), "changed");
        }
      }
      case "pattern", "multipleOf", "uniqueItems" ->
          bound(side, key, old, now, place, (first, second) -> true);
      case "properties" -> properties(side, old, now, place);
      case "items" -> {
        if (old.isMissingNode() || now.isMissingNode()) {
          bound(side, key, old, now, place, (first, second) -> true);
        } else {
          schema(side, old, now, place.at("[]"));
        }
      }
      case "additionalProperties", "unevaluatedProperties" ->
          openProperties(side, key, old, now, place);
      case "allOf", "anyOf", "oneOf" -> {
        if (side == Side.REQUEST && !key.equals("allOf") && old.isArray() && now.isArray()) {
          alternatives(key, old, now, place.at(" " + key));
          return;
        }
        if (old.size() != now.size()) {
          report(place.at(" " + key), "changed its members");
          return;
        }
        if (key.equals("allOf")) {
          for (int i = 0; i < old.size(); i++) {
            schema(side, old.get(i), now.get(i), place.at(" " + key + "[" + i + "]"));
          }
        } else {
          answers(old, now, place.at(" " + key));
        }
      }
      default -> unknown(union(TEXT, SCHEMA_TEXT), key, old, now, place.at(" "));
    }
  }

  /**
   * As alternativas do pedido: a ordem não conta, e uma a mais passa. No {@code oneOf}, o valor que
   * casa com duas é recusado; por isso a alternativa nova precisa ser distinta de todas as outras.
   */
  private void alternatives(String key, JsonNode old, JsonNode now, Place place) {
    List<JsonNode> left = new ArrayList<>();
    now.forEach(left::add);
    List<JsonNode> changed = new ArrayList<>();
    for (JsonNode member : old) {
      if (!left.remove(member)) {
        changed.add(member);
      }
    }
    for (JsonNode member : changed) {
      JsonNode current =
          left.stream()
              .filter(candidate -> accepts(Side.REQUEST, member, candidate))
              .findFirst()
              .orElse(null);
      if (current == null) {
        report(place, "no longer accepts one of its members");
      } else {
        left.remove(current);
      }
    }
    if (key.equals("oneOf")
        && left.stream().anyMatch(added -> !FlatSchema.distinctFromTheOthers(added, now))) {
      report(place, "has a new member that may match the same value as another");
    }
  }

  /**
   * As alternativas da resposta, tantas quantas antes: a ordem não conta. Cada uma é comparada com
   * a que ainda não tem par e a atende; se nenhuma atende, com a primeira que sobra, para a
   * mensagem dizer o que mudou.
   */
  private void answers(JsonNode old, JsonNode now, Place place) {
    List<JsonNode> left = new ArrayList<>();
    now.forEach(left::add);
    Map<Integer, JsonNode> changed = new LinkedHashMap<>();
    for (int i = 0; i < old.size(); i++) {
      if (!left.remove(old.get(i))) {
        changed.put(i, old.get(i));
      }
    }
    changed
        .values()
        .removeIf(member -> {
          JsonNode current =
              left.stream()
                  .filter(candidate -> accepts(Side.RESPONSE, member, candidate))
                  .findFirst()
                  .orElse(null);
          return current != null && left.remove(current);
        });
    changed.forEach((index, member) ->
        schema(Side.RESPONSE, member, left.removeFirst(), place.at("[" + index + "]")));
  }

  /** Compara à parte, para achar o par de um membro sem registrar as tentativas. */
  private boolean accepts(Side side, JsonNode old, JsonNode now) {
    Set<Break> found = breaks;
    breaks = new LinkedHashSet<>();
    try {
      schema(side, old, now, new Place(Set.of(), ""));
      return breaks.isEmpty();
    } finally {
      breaks = found;
    }
  }

  /** Na requisição, tipo a mais passa. Na resposta, qualquer diferença quebra quem lê. */
  private void types(Side side, Set<String> old, Set<String> now, Place place) {
    boolean looser = now.isEmpty() || (!old.isEmpty() && now.containsAll(old));
    if (!old.equals(now) && !(side == Side.REQUEST && looser)) {
      report(place.at(" type"), "changed from " + old + " to " + now);
    }
  }

  /**
   * Os valores aceitos por {@code enum} ou {@code const}: nenhum sai do pedido nem entra na
   * resposta.
   */
  private void values(Side side, JsonNode old, JsonNode now, Place place) {
    Set<JsonNode> before = allowed(old);
    Set<JsonNode> after = allowed(now);
    Set<JsonNode> wider = side == Side.REQUEST ? after : before;
    Set<JsonNode> narrower = side == Side.REQUEST ? before : after;
    if (wider.isEmpty()) {
      return;
    }
    if (narrower.isEmpty()) {
      report(
          place,
          side == Side.REQUEST
              ? "now accepts a closed list of values"
              : "opened its list of values");
      return;
    }
    Set<JsonNode> lost = new LinkedHashSet<>(narrower);
    lost.removeAll(wider);
    if (!lost.isEmpty()) {
      report(
          place, side == Side.REQUEST ? "no longer accepts " + lost : "may answer the new " + lost);
    }
  }

  private static Set<JsonNode> allowed(JsonNode schema) {
    Set<JsonNode> values = new LinkedHashSet<>();
    schema.path("enum").forEach(values::add);
    if (schema.has("const")) {
      values.add(schema.get("const"));
    }
    return values;
  }

  private void required(Side side, JsonNode old, JsonNode now, Place place) {
    Set<String> before = texts(old.path("required"));
    Set<String> after = texts(now.path("required"));
    if (side == Side.REQUEST) {
      after.removeAll(before);
      after.forEach(name -> report(place.at("." + name), "became required in the request"));
    } else {
      before.removeAll(after);
      before.removeIf(name -> !now.path("properties").has(name));
      before.forEach(name -> report(place.at("." + name), "is no longer required in the response"));
    }
  }

  private void properties(Side side, JsonNode old, JsonNode now, Place place) {
    for (Map.Entry<String, JsonNode> property : old.properties()) {
      Place at = place.at("." + property.getKey());
      JsonNode current = now.path(property.getKey());
      if (current.isMissingNode()) {
        report(at, "removed from the " + side.name().toLowerCase(Locale.ROOT));
      } else {
        schema(side, property.getValue(), current, at);
      }
    }
  }

  /**
   * Campos não declarados. No pedido, quebra quem os manda fechar o objeto ou dar tipo a eles. Na
   * resposta, quebra fechar o que era aberto de propósito ou soltar o tipo; o integrador já tolera
   * campo novo, e a resposta que não dizia nada pode passar a dizer que é fechada.
   */
  private void openProperties(Side side, String key, JsonNode old, JsonNode now, Place place) {
    if (old.isObject() && now.isObject()) {
      schema(side, old, now, place.at("[*]"));
      return;
    }
    boolean closed = now.isBoolean() && !now.asBoolean();
    boolean wasClosed = old.isBoolean() && !old.asBoolean();
    boolean wasOpen = old.isBoolean() && old.asBoolean();
    boolean incompatible =
        side == Side.REQUEST
            ? !wasClosed && (closed || now.isObject())
            : old.isObject() || (wasOpen && closed);
    if (incompatible) {
      report(place.at(" " + key), "changed");
    }
  }

  /**
   * Restrição que só estreita ou só alarga. No pedido, quebra a que entra ou estreita; na resposta,
   * a que sai ou alarga, porque o integrador contou com ela.
   */
  private void bound(
      Side side,
      String key,
      JsonNode old,
      JsonNode now,
      Place place,
      BiPredicate<JsonNode, JsonNode> narrows) {
    boolean incompatible;
    if (old.isMissingNode() || now.isMissingNode()) {
      incompatible = old.isMissingNode() == (side == Side.REQUEST);
    } else {
      incompatible = side == Side.REQUEST ? narrows.test(old, now) : narrows.test(now, old);
    }
    if (incompatible) {
      report(place.at(" " + key), side == Side.REQUEST ? "is stricter" : "is looser");
    }
  }

  // Apoio

  /** Ao entrar num componente, o lugar passa a ser contado a partir dele. */
  private Place enter(JsonNode old, JsonNode now, Place outer) {
    Set<String> names = new LinkedHashSet<>();
    before.component(old).ifPresent(names::add);
    after.component(now).ifPresent(names::add);
    return names.isEmpty() ? outer : new Place(names, String.join("/", names));
  }

  /** Campo sem regra própria: só o texto pode mudar. */
  private void unknown(Set<String> text, String key, JsonNode old, JsonNode now, Place place) {
    if (!text.contains(key) && !old.equals(now)) {
      report(place.at(key), "changed, and no rule covers it");
    }
  }

  private void report(Place place, String change) {
    breaks.add(
        new Break(
            operation, union(operationNames, place.components()), place.path() + " " + change));
  }

  private void reportNamed(Set<String> names, String change) {
    breaks.add(new Break("", names, change));
  }

  private static boolean sameWithoutText(JsonNode old, JsonNode now) {
    return now.isObject()
        && keys(old, now).stream()
            .filter(key -> !TEXT.contains(key))
            .allMatch(key -> at(old, key).equals(at(now, key)));
  }

  private static JsonNode at(JsonNode node, String key) {
    JsonNode value = node.get(key);
    return value == null ? MissingNode.getInstance() : value;
  }

  private static double number(JsonNode node) {
    return node.asDouble();
  }

  private static boolean isTrue(JsonNode node, String key) {
    return node.path(key).asBoolean(false);
  }

  private static Set<String> keys(JsonNode old, JsonNode now) {
    Set<String> keys = new LinkedHashSet<>(old.propertyNames());
    keys.addAll(now.propertyNames());
    return keys;
  }

  /** Os textos de uma lista, ou o texto sozinho. */
  private static Set<String> texts(JsonNode node) {
    Set<String> texts = new TreeSet<>();
    if (node.isString()) {
      texts.add(node.asString());
    }
    node.forEach(item -> texts.add(item.asString(item.toString())));
    return texts;
  }

  private static List<String> column(JsonNode list, String field) {
    List<String> values = new ArrayList<>();
    list.forEach(item -> values.add(item.path(field).asString("")));
    return values;
  }

  private static <T> Set<T> union(Set<T> first, Set<T> second) {
    Set<T> all = new LinkedHashSet<>(first);
    all.addAll(second);
    return all;
  }
}
