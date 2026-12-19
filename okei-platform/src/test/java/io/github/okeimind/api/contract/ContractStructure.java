package io.github.okeimind.api.contract;

import com.networknt.schema.Error;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import io.github.okeimind.api.contract.OpenApiContract.Operation;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Conferências do contrato que não dependem do código: meta-esquema do OpenAPI 3.1, referências,
 * servidor, respostas, escopos, marcador de disponibilidade, {@code Idempotency-Key} e {@code
 * X-Request-Id}. Cada método devolve a lista de problemas; vazia quando o contrato passa.
 */
final class ContractStructure {

  /** Escopos de API aceitos em {@code x-scopes}. Lista fixa, não lida do código. */
  static final Set<String> SCOPES =
      Set.of(
          "envelopes:read",
          "envelopes:write",
          "files:write",
          "webhooks:manage",
          "credentials:manage",
          "accounts:manage",
          "usage:read");

  /** Frase que toda operação com {@code accounts:manage} traz na descrição. */
  static final String ORGANIZATION_ONLY = "Exclusiva da credencial de organização.";

  static final String REQUEST_ID_PARAMETER = "#/components/parameters/RequestId";
  static final String REQUEST_ID_HEADER = "#/components/headers/RequestId";
  static final String IDEMPOTENCY_KEY = "#/components/parameters/IdempotencyKey";

  private static final String OAS = "https://spec.openapis.org/oas/3.1/";
  private static final String META_SCHEMA = OAS + "schema-base/2025-11-23";
  private static final Pattern PATH_VARIABLE = Pattern.compile("\\{([^}]*)}");

  private static final Schema OPENAPI_31 = metaSchema();

  private ContractStructure() {}

  /** Todos os problemas de estrutura do contrato. */
  static List<String> problems(OpenApiContract contract) {
    List<String> problems = new ArrayList<>();
    problems.addAll(metaSchema(contract));
    problems.addAll(references(contract));
    problems.addAll(servers(contract));
    problems.addAll(responses(contract));
    problems.addAll(pathVariables(contract));
    problems.addAll(scopes(contract));
    problems.addAll(availability(contract));
    problems.addAll(idempotencyKey(contract));
    problems.addAll(requestId(contract));
    return problems;
  }

  /** Validação contra o meta-esquema do OpenAPI 3.1 com o dialeto de esquema, sem rede. */
  static List<String> metaSchema(OpenApiContract contract) {
    List<String> problems = new ArrayList<>();
    if (!contract.root().path("openapi").asString("").startsWith("3.1.")) {
      problems.add("openapi is not 3.1.x");
    }
    List<Error> errors = OPENAPI_31.validate(contract.root().toString(), InputFormat.JSON);
    for (Error error : errors) {
      problems.add("meta-schema: " + error.getInstanceLocation() + " " + error.getMessage());
    }
    return problems;
  }

  /** Só referência local a {@code #/components/...}, e toda ela resolve. */
  static List<String> references(OpenApiContract contract) {
    List<String> problems = new ArrayList<>();
    walk(
        contract.root(),
        "#",
        (location, node) -> {
          JsonNode reference = node.get("$ref");
          if (reference == null) {
            return;
          }
          String value = reference.asString("");
          if (!value.startsWith("#/components/")) {
            problems.add("non-local reference at " + location + ": " + value);
          } else if (contract.target(value).isEmpty()) {
            problems.add("unresolved reference at " + location + ": " + value);
          }
        });
    return problems;
  }

  /** {@code servers} traz só o caminho relativo {@code /v1}. */
  static List<String> servers(OpenApiContract contract) {
    JsonNode servers = contract.root().path("servers");
    if (servers.size() == 1
        && servers.get(0).size() == 1
        && OpenApiContract.SERVER.equals(servers.get(0).path("url").asString(""))) {
      return List.of();
    }
    return List.of("servers must be exactly [{url: /v1}]: " + servers);
  }

  /**
   * Toda operação tem {@code responses}, com uma de sucesso, a 401 e a 403; a que tem variável de
   * caminho também tem a 404.
   */
  static List<String> responses(OpenApiContract contract) {
    List<String> problems = new ArrayList<>();
    for (Operation operation : contract.operations()) {
      JsonNode responses = operation.node().get("responses");
      if (responses == null || responses.isEmpty()) {
        problems.add(operation + " has no responses");
        continue;
      }
      boolean success = false;
      for (Map.Entry<String, JsonNode> entry : responses.properties()) {
        success |= entry.getKey().startsWith("2");
      }
      if (!success) {
        problems.add(operation + " has no success response");
      }
      requireResponse(operation, responses, "401", "Unauthorized", problems);
      requireResponse(operation, responses, "403", "Forbidden", problems);
      if (operation.path().contains("{")) {
        requireResponse(operation, responses, "404", "NotFound", problems);
      }
    }
    return problems;
  }

  /** Toda variável do caminho tem um parâmetro {@code in: path} com o mesmo nome, e vice-versa. */
  static List<String> pathVariables(OpenApiContract contract) {
    List<String> problems = new ArrayList<>();
    for (Operation operation : contract.operations()) {
      Set<String> variables = new LinkedHashSet<>();
      Matcher matcher = PATH_VARIABLE.matcher(operation.path());
      while (matcher.find()) {
        variables.add(matcher.group(1));
      }
      Set<String> declared = new LinkedHashSet<>();
      for (JsonNode parameter : operation.parameters()) {
        JsonNode resolved = resolveQuietly(contract, parameter);
        if ("path".equals(resolved.path("in").asString(""))) {
          declared.add(resolved.path("name").asString(""));
        }
      }
      if (!variables.equals(declared)) {
        problems.add(operation + " path variables " + variables + " but parameters " + declared);
      }
    }
    return problems;
  }

  /**
   * Toda operação tem {@code operationId} único e {@code x-scopes} com escopos da lista fixa; a
   * operação com {@code accounts:manage} diz na descrição que é exclusiva da organização.
   */
  static List<String> scopes(OpenApiContract contract) {
    List<String> problems = new ArrayList<>();
    Set<String> ids = new HashSet<>();
    for (Operation operation : contract.operations()) {
      if (operation.operationId().isEmpty()) {
        problems.add(operation + " has no operationId");
      } else if (!ids.add(operation.operationId())) {
        problems.add(operation + " repeats the operationId");
      }
      JsonNode scopes = operation.node().get("x-scopes");
      if (scopes == null || !scopes.isArray() || scopes.isEmpty()) {
        problems.add(operation + " has no x-scopes");
        continue;
      }
      for (JsonNode scope : scopes) {
        if (!SCOPES.contains(scope.asString(""))) {
          problems.add(operation + " declares a scope outside the list: " + scope);
        }
        if (scope.asString("").equals("accounts:manage")
            && !operation.node().path("description").asString("").contains(ORGANIZATION_ONLY)) {
          problems.add(operation + " uses accounts:manage without saying it is organization-only");
        }
      }
    }
    return problems;
  }

  /** {@code x-availability} ausente, {@code planned} ou {@code implemented}. */
  static List<String> availability(OpenApiContract contract) {
    List<String> problems = new ArrayList<>();
    for (Operation operation : contract.operations()) {
      String value = operation.availability();
      if (!value.equals("planned") && !value.equals("implemented")) {
        problems.add(operation + " has x-availability " + value);
      }
    }
    return problems;
  }

  /** Todo {@code POST} aceita a {@code Idempotency-Key}, opcional. */
  static List<String> idempotencyKey(OpenApiContract contract) {
    List<String> problems = new ArrayList<>();
    for (Operation operation : contract.operations()) {
      if (!operation.method().equals("POST")) {
        continue;
      }
      boolean declared = false;
      for (JsonNode parameter : operation.parameters()) {
        if (IDEMPOTENCY_KEY.equals(parameter.path("$ref").asString(""))) {
          declared = true;
          JsonNode resolved = resolveQuietly(contract, parameter);
          if (resolved.path("required").asBoolean(false)) {
            problems.add(operation + " declares Idempotency-Key as required");
          }
        }
      }
      if (!declared) {
        problems.add(operation + " does not accept the Idempotency-Key");
      }
    }
    return problems;
  }

  /**
   * Toda operação aceita o {@code X-Request-Id} pelo parâmetro reutilizável, e toda resposta, de
   * sucesso e de erro, o devolve pelo cabeçalho reutilizável.
   */
  static List<String> requestId(OpenApiContract contract) {
    List<String> problems = new ArrayList<>();
    for (Operation operation : contract.operations()) {
      boolean accepted =
          operation.parameters().stream()
              .anyMatch(
                  parameter -> REQUEST_ID_PARAMETER.equals(parameter.path("$ref").asString("")));
      if (!accepted) {
        problems.add(operation + " does not accept X-Request-Id");
      }
      for (Map.Entry<String, JsonNode> response : operation.node().path("responses").properties()) {
        JsonNode resolved = resolveQuietly(contract, response.getValue());
        String header = resolved.path("headers").path("X-Request-Id").path("$ref").asString("");
        if (!REQUEST_ID_HEADER.equals(header)) {
          problems.add(operation + " response " + response.getKey() + " lacks X-Request-Id");
        }
      }
    }
    return problems;
  }

  private static void requireResponse(
      Operation operation,
      JsonNode responses,
      String status,
      String component,
      List<String> problems) {
    String expected = "#/components/responses/" + component;
    if (!expected.equals(responses.path(status).path("$ref").asString(""))) {
      problems.add(operation + " lacks the " + status + " response " + expected);
    }
  }

  private static JsonNode resolveQuietly(OpenApiContract contract, JsonNode node) {
    try {
      return contract.resolve(node);
    } catch (IllegalArgumentException error) {
      return node;
    }
  }

  interface Visitor {
    void visit(String location, JsonNode node);
  }

  /** Percorre todos os objetos da árvore, com o ponteiro de cada um. */
  static void walk(JsonNode node, String location, Visitor visitor) {
    if (node.isObject()) {
      visitor.visit(location, node);
      for (Map.Entry<String, JsonNode> entry : node.properties()) {
        walk(entry.getValue(), location + "/" + entry.getKey().replace("/", "~1"), visitor);
      }
    } else if (node.isArray()) {
      for (int index = 0; index < node.size(); index++) {
        walk(node.get(index), location + "/" + index, visitor);
      }
    }
  }

  /** O meta-esquema do OpenAPI 3.1, lido dos recursos do teste; nada vem da rede. */
  private static Schema metaSchema() {
    SchemaRegistry registry =
        SchemaRegistry.withDefaultDialect(
            SpecificationVersion.DRAFT_2020_12,
            builder ->
                builder.schemaIdResolvers(resolvers ->
                    resolvers.mappings(
                        Map.of(
                            OAS + "schema-base/2025-11-23",
                            "classpath:openapi/oas-3.1/schema-base-2025-11-23.json",
                            OAS + "schema/2025-11-23",
                            "classpath:openapi/oas-3.1/schema-2025-11-23.json",
                            OAS + "dialect/2024-11-10",
                            "classpath:openapi/oas-3.1/dialect-2024-11-10.json",
                            OAS + "meta/2024-11-10",
                            "classpath:openapi/oas-3.1/meta-2024-11-10.json"))));
    return registry.getSchema(SchemaLocation.of(META_SCHEMA));
  }
}
