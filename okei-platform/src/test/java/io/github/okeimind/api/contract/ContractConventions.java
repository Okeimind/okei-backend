package io.github.okeimind.api.contract;

import io.github.okeimind.api.contract.OpenApiContract.Operation;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Convenções comuns do contrato: datas, paginação, conta-alvo, teto de corpo, limite de
 * requisições, idempotência e o esquema {@code Error}. Cada método devolve a lista de problemas;
 * vazia quando o contrato passa.
 */
final class ContractConventions {

  /**
   * Rotas da organização: a credencial de organização as chama sem conta-alvo, e elas não levam a
   * marca {@code x-target-account}. Lista literal; toda outra operação é de negócio e leva a marca.
   */
  static final Set<String> ORGANIZATION_ROUTES =
      Set.of(
          "createAccount",
          "listAccounts",
          "getAccount",
          "updateAccount",
          "deactivateAccount",
          "createCredential",
          "listCredentials",
          "getCredential",
          "rotateCredential",
          "revokeCredential",
          "getUsage");

  static final String TARGET_ACCOUNT = "x-target-account";
  static final String TIMESTAMP = "#/components/schemas/Timestamp";
  static final String ACCOUNT_ID = "account_id";

  private static final String RESPONSES = "#/components/responses/";

  /** Cabeçalhos de limite restante, como o contrato os escreve. */
  static final List<String> RATE_LIMIT_HEADERS =
      List.of("X-RateLimit-Limit", "X-RateLimit-Remaining", "X-RateLimit-Reset");

  /**
   * Status que saem antes do limite de requisições, sem os cabeçalhos dele: a recusa do corpo pelo
   * filtro, a da credencial e a de admissão. O 400 está aqui porque a resposta comum cobre também o
   * do filtro. O 403 fica de fora: ele só sai depois de a credencial consumir uma ficha.
   */
  private static final Set<String> BEFORE_THE_LIMIT = Set.of("400", "401", "413", "415", "503");

  private static final Pattern INSTANT = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}.*");

  private ContractConventions() {}

  /** Todos os problemas de convenção. */
  static List<String> problems(OpenApiContract contract) {
    List<String> problems = new ArrayList<>();
    problems.addAll(dates(contract));
    problems.addAll(pagination(contract));
    problems.addAll(targetAccount(contract));
    problems.addAll(commonResponses(contract));
    problems.addAll(errorSchema(contract));
    return problems;
  }

  /**
   * Instante só pelo esquema {@code Timestamp}: nenhum {@code format: date}, nenhum {@code format:
   * date-time} fora dele, e todo exemplo de instante em UTC, com {@code Z}.
   */
  static List<String> dates(OpenApiContract contract) {
    List<String> problems = new ArrayList<>();
    ContractStructure.walk(
        contract.root(),
        "#",
        (location, node) -> {
          String format = node.path("format").asString("");
          if (format.equals("date")) {
            problems.add("format date at " + location);
          }
          if (format.equals("date-time") && !location.equals(TIMESTAMP)) {
            problems.add("date-time outside the Timestamp schema at " + location);
          }
          for (Map.Entry<String, JsonNode> entry : node.properties()) {
            JsonNode value = entry.getValue();
            if (value.isString()
                && INSTANT.matcher(value.asString()).matches()
                && !value.asString().endsWith("Z")) {
              problems.add("instant without Z at " + location + "/" + entry.getKey());
            }
          }
        });
    walkArrays(contract.root(), "#", problems);
    return problems;
  }

  /**
   * Operação que responde uma lista ({@code ...List}) aceita {@code limit} e {@code cursor}, e a
   * lista traz {@code next_cursor}; o {@code limit} tem padrão 20 e máximo 100.
   */
  static List<String> pagination(OpenApiContract contract) {
    List<String> problems = new ArrayList<>();
    JsonNode limit = contract.root().at("/components/parameters/Limit/schema");
    if (limit.path("default").asInt(-1) != 20 || limit.path("maximum").asInt(-1) != 100) {
      problems.add("limit must have default 20 and maximum 100");
    }
    for (Operation operation : contract.operations()) {
      JsonNode schema =
          operation
              .node()
              .path("responses")
              .path("200")
              .path("content")
              .path("application/json")
              .path("schema")
              .path("$ref");
      String reference = schema.asString("");
      if (!reference.endsWith("List")) {
        continue;
      }
      List<String> parameters = references(operation);
      for (String expected : List.of("Limit", "Cursor")) {
        if (!parameters.contains("#/components/parameters/" + expected)) {
          problems.add(operation + " lists without the " + expected + " parameter");
        }
      }
      JsonNode list = contract.root().at(reference.substring(1));
      boolean required = false;
      for (JsonNode name : list.path("required")) {
        required |= name.asString("").equals("next_cursor");
      }
      if (!list.path("properties").has("next_cursor") || !required) {
        problems.add(reference + " without next_cursor");
      }
    }
    return problems;
  }

  /**
   * Toda operação é rota da organização (lista literal) ou tem {@code x-target-account: required},
   * nunca as duas coisas e nunca nenhuma; a marcada aceita o {@code account_id} de consulta.
   */
  static List<String> targetAccount(OpenApiContract contract) {
    List<String> problems = new ArrayList<>();
    for (Operation operation : contract.operations()) {
      JsonNode marker = operation.node().get(TARGET_ACCOUNT);
      boolean organization = ORGANIZATION_ROUTES.contains(operation.operationId());
      if (marker != null && !marker.asString("").equals("required")) {
        problems.add(operation + " has " + TARGET_ACCOUNT + " " + marker);
      } else if (organization && marker != null) {
        problems.add(operation + " is an organization route and requires a target account");
      } else if (!organization && marker == null) {
        problems.add(operation + " is neither an organization route nor marked " + TARGET_ACCOUNT);
      } else if (marker != null && !acceptsAccountId(contract, operation)) {
        problems.add(operation + " requires a target account without the account_id parameter");
      }
    }
    return problems;
  }

  /**
   * Respostas comuns: 429 em toda operação; 413 em toda operação com corpo; 409 com {@code
   * Retry-After} em todo {@code POST}, pela {@code Idempotency-Key}; os cabeçalhos de limite
   * restante em toda resposta depois do limite, e em nenhuma antes dele.
   */
  static List<String> commonResponses(OpenApiContract contract) {
    List<String> problems = new ArrayList<>();
    for (Operation operation : contract.operations()) {
      JsonNode responses = operation.node().path("responses");
      require(operation, responses, "429", "TooManyRequests", problems);
      if (operation.node().has("requestBody")) {
        require(operation, responses, "413", "PayloadTooLarge", problems);
      }
      if (operation.method().equals("POST")) {
        require(operation, responses, "409", "Conflict", problems);
      }
    }
    JsonNode tooMany = contract.root().at("/components/responses/TooManyRequests/headers");
    for (String header :
        List.of("Retry-After", "X-RateLimit-Limit", "X-RateLimit-Remaining", "X-RateLimit-Reset")) {
      if (!tooMany.has(header)) {
        problems.add("429 response without " + header);
      } else if (RATE_LIMIT_HEADERS.contains(header)
          && !TooManyRequestsContract.optional(tooMany.path(header))) {
        problems.add("429 response with " + header + " not declared optional");
      }
    }
    if (!contract.root().at("/components/responses/Conflict/headers").has("Retry-After")) {
      problems.add("409 response without Retry-After");
    }
    problems.addAll(rateLimitHeaders(contract));
    return problems;
  }

  /**
   * Os cabeçalhos de limite restante, por status, nos dois sentidos: a resposta que vem antes do
   * limite não declara nenhum, e toda outra, de sucesso ou de erro, declara os três.
   */
  static List<String> rateLimitHeaders(OpenApiContract contract) {
    List<String> problems = new ArrayList<>();
    for (Operation operation : contract.operations()) {
      for (Map.Entry<String, JsonNode> response : operation.node().path("responses").properties()) {
        boolean expected = !BEFORE_THE_LIMIT.contains(response.getKey());
        JsonNode headers = contract.resolve(response.getValue()).path("headers");
        for (String header : RATE_LIMIT_HEADERS) {
          if (headers.has(header) != expected) {
            problems.add(
                operation
                    + " "
                    + response.getKey()
                    + (expected ? " response without " : " response before the limit with ")
                    + header);
          }
        }
      }
    }
    return problems;
  }

  /** O esquema {@code Error} tem {@code fields} com até 20 itens e {@code fields_truncated}. */
  static List<String> errorSchema(OpenApiContract contract) {
    List<String> problems = new ArrayList<>();
    JsonNode error = contract.root().at("/components/schemas/Error/properties/error/properties");
    if (error.path("fields").path("maxItems").asInt(-1) != 20) {
      problems.add("Error.fields without maxItems 20");
    }
    if (!"boolean".equals(error.path("fields_truncated").path("type").asString(""))) {
      problems.add("Error without the boolean fields_truncated");
    }
    return problems;
  }

  private static boolean acceptsAccountId(OpenApiContract contract, Operation operation) {
    for (JsonNode parameter : operation.parameters()) {
      JsonNode resolved = contract.resolve(parameter);
      if (ACCOUNT_ID.equals(resolved.path("name").asString(""))
          && "query".equals(resolved.path("in").asString(""))) {
        return true;
      }
    }
    return false;
  }

  private static List<String> references(Operation operation) {
    List<String> references = new ArrayList<>();
    operation.parameters().forEach(node -> references.add(node.path("$ref").asString("")));
    return references;
  }

  private static void require(
      Operation operation, JsonNode responses, String status, String name, List<String> problems) {
    if (!(RESPONSES + name).equals(responses.path(status).path("$ref").asString(""))) {
      problems.add(operation + " lacks the " + status + " response " + RESPONSES + name);
    }
  }

  /** Exemplos em lista ({@code examples: [...]}) também passam pela regra do {@code Z}. */
  private static void walkArrays(JsonNode node, String location, List<String> problems) {
    if (node.isArray()) {
      for (int index = 0; index < node.size(); index++) {
        JsonNode item = node.get(index);
        if (item.isString()
            && INSTANT.matcher(item.asString()).matches()
            && !item.asString().endsWith("Z")) {
          problems.add("instant without Z at " + location + "/" + index);
        }
        walkArrays(item, location + "/" + index, problems);
      }
    } else if (node.isObject()) {
      for (Map.Entry<String, JsonNode> entry : node.properties()) {
        walkArrays(entry.getValue(), location + "/" + entry.getKey(), problems);
      }
    }
  }
}
