package io.github.okeimind.api.contract;

import io.github.okeimind.api.contract.OpenApiContract.Operation;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * O contrato com todo {@code $ref} trocado pelo que ele aponta. Guarda de qual componente veio cada
 * trecho, para a comparação dizer quem mudou. Um componente que se contém fica com a referência no
 * ponto em que o ciclo fecha.
 */
final class ResolvedContract {

  private static final String REFERENCE = "$ref";

  /** O que pode acompanhar um {@code $ref} e vale no lugar do texto do componente. */
  private static final Set<String> BESIDE_A_REFERENCE = Set.of("summary", "description");

  private final OpenApiContract source;
  private final Map<JsonNode, String> components = new IdentityHashMap<>();
  private final ObjectNode root;

  ResolvedContract(OpenApiContract source) {
    this.source = source;
    this.root = (ObjectNode) expand(source.root(), new ArrayDeque<>());
  }

  ObjectNode root() {
    return root;
  }

  /** Nome do componente que o nó é, quando ele entrou no lugar de um {@code $ref}. */
  Optional<String> component(JsonNode node) {
    return Optional.ofNullable(components.get(node));
  }

  /** As operações resolvidas, pelo método e pelo caminho. */
  Map<String, Operation> operations() {
    Map<String, Operation> operations = new LinkedHashMap<>();
    OpenApiContract.operationsOf(root)
        .forEach(
            operation -> operations.put(operation.method() + " " + operation.path(), operation));
    return operations;
  }

  private JsonNode expand(JsonNode node, Deque<String> open) {
    if (node instanceof ArrayNode array) {
      ArrayNode copy = JsonNodeFactory.instance.arrayNode();
      array.forEach(item -> copy.add(expand(item, open)));
      return copy;
    }
    if (!(node instanceof ObjectNode object)) {
      return node;
    }
    JsonNode reference = object.get(REFERENCE);
    if (reference == null || !reference.isString()) {
      ObjectNode copy = JsonNodeFactory.instance.objectNode();
      object
          .properties()
          .forEach(entry -> copy.set(entry.getKey(), expand(entry.getValue(), open)));
      return copy;
    }
    return follow(object, reference.asString(), open);
  }

  private JsonNode follow(ObjectNode object, String reference, Deque<String> open) {
    if (open.contains(reference)) {
      return object.deepCopy();
    }
    JsonNode target =
        source
            .target(reference)
            .orElseThrow(() -> new IllegalArgumentException("unresolved reference " + reference));
    open.push(reference);
    JsonNode copy = expand(target, open);
    open.pop();
    for (Map.Entry<String, JsonNode> beside : object.properties()) {
      if (beside.getKey().equals(REFERENCE)) {
        continue;
      }
      if (!BESIDE_A_REFERENCE.contains(beside.getKey()) || !(copy instanceof ObjectNode)) {
        throw new IllegalArgumentException(
            beside.getKey() + " beside the reference " + reference + " is not supported");
      }
      ((ObjectNode) copy).set(beside.getKey(), beside.getValue());
    }
    if (copy instanceof ObjectNode) {
      components.put(copy, reference.substring(reference.lastIndexOf('/') + 1));
    }
    return copy;
  }

  /**
   * Os nomes do que mudou de um contrato para o outro: o {@code operationId} de cada operação, o
   * nome de cada componente e, fora deles, a seção do documento ({@code info}, {@code servers}). A
   * operação que só usa um componente alterado não entra: quem mudou foi o componente.
   */
  static Set<String> changedNames(ResolvedContract before, ResolvedContract after) {
    Set<String> names = new LinkedHashSet<>();
    if (before.root.equals(after.root)) {
      return names;
    }
    names.addAll(changed(before.parts(), after.parts()));
    if (names.isEmpty()) {
      throw new IllegalStateException("the contract changed in a part without a name");
    }
    return names;
  }

  /** Um trecho com nome: o texto como está escrito e o mesmo trecho resolvido. */
  private record Part(String name, JsonNode written, JsonNode resolved) {}

  private static Set<String> changed(Map<String, Part> before, Map<String, Part> after) {
    Set<String> names = new LinkedHashSet<>();
    Set<String> keys = new LinkedHashSet<>(before.keySet());
    keys.addAll(after.keySet());
    for (String key : keys) {
      Part old = before.get(key);
      Part current = after.get(key);
      if (old == null || current == null) {
        names.add((old == null ? current : old).name());
      } else if (!old.written().equals(current.written())
          && !old.resolved().equals(current.resolved())) {
        names.add(old.name());
        names.add(current.name());
      }
    }
    return names;
  }

  /** Todas as partes do documento, cada uma sob uma chave única. */
  private Map<String, Part> parts() {
    Map<String, Part> parts = new LinkedHashMap<>();
    ObjectNode written = source.root();
    for (Map.Entry<String, JsonNode> section : written.properties()) {
      String name = section.getKey();
      if (name.equals("paths")) {
        pathParts(section.getValue(), parts);
      } else if (name.equals("components")) {
        componentParts(section.getValue(), parts);
      } else {
        parts.put(name, new Part(name, section.getValue(), root.get(name)));
      }
    }
    return parts;
  }

  private void componentParts(JsonNode written, Map<String, Part> parts) {
    for (Map.Entry<String, JsonNode> kind : written.properties()) {
      for (Map.Entry<String, JsonNode> component : kind.getValue().properties()) {
        JsonNode resolved = root.path("components").path(kind.getKey()).path(component.getKey());
        parts.put(
            "components/" + kind.getKey() + "/" + component.getKey(),
            new Part(component.getKey(), component.getValue(), resolved));
      }
    }
  }

  /** Cada operação com o caminho, o método e o que o caminho declara para todas elas. */
  private void pathParts(JsonNode written, Map<String, Part> parts) {
    for (Map.Entry<String, JsonNode> path : written.properties()) {
      JsonNode resolvedPath = root.path("paths").path(path.getKey());
      boolean named = false;
      for (Map.Entry<String, JsonNode> entry : path.getValue().properties()) {
        String method = entry.getKey();
        if (OpenApiContract.METHODS.contains(method)) {
          String id = entry.getValue().path("operationId").asString(method + " " + path.getKey());
          parts.put(
              "paths/" + method + " " + path.getKey(),
              new Part(
                  id,
                  operation(path.getKey(), method, path.getValue()),
                  operation(path.getKey(), method, resolvedPath)));
          named = true;
        }
      }
      if (!named) {
        parts.put("paths/" + path.getKey(), new Part(path.getKey(), path.getValue(), resolvedPath));
      }
    }
  }

  private static ObjectNode operation(String path, String method, JsonNode item) {
    ObjectNode operation = JsonNodeFactory.instance.objectNode();
    operation.put("path", path).put("method", method);
    ObjectNode shared = operation.putObject("shared");
    item.properties().stream()
        .filter(entry -> !OpenApiContract.METHODS.contains(entry.getKey()))
        .forEach(entry -> shared.set(entry.getKey(), entry.getValue()));
    operation.set("operation", item.path(method));
    return operation;
  }
}
