package io.github.okeimind.api.contract;

import io.github.okeimind.api.contract.OpenApiContract.Operation;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Lint do contrato: nomes de identificador, onde o link de assinatura aparece, segredo em exemplo,
 * corpo de requisição fechado e conteúdo que não pode ir a um repositório público. Cada método
 * devolve a lista de problemas; vazia quando o contrato passa.
 */
final class ContractLint {

  /** Nomes terminados em {@code _id} que não são id de recurso, com o motivo. */
  static final Map<String, String> NOT_RESOURCE_IDS =
      Map.of("request_id", "identificador de correlação da requisição, não de um recurso");

  /** Esquemas em que o {@code signing_url} pode aparecer, e a operação que responde com cada um. */
  static final Map<String, String> SIGNING_URL_SCHEMAS =
      Map.of("CreatedSigner", "createEnvelope", "SigningLinkReissued", "reissueSigningLink");

  /** Nomes de propriedade que levariam link ou token de assinatura. */
  static final Set<String> LINK_OR_TOKEN_NAMES =
      Set.of("token", "signing_link", "signing_token", "link");

  /** Frase obrigatória na descrição do lembrete. */
  static final String REMINDER_NOTE = "não devolve link nem token";

  private static final String SIGNING_URL = "signing_url";
  private static final String SCHEMAS = "#/components/schemas/";
  private static final Pattern CAMEL_CASE_ID = Pattern.compile(".*[a-z0-9](Id|ID)$");
  private static final Pattern ID_WORDS = Pattern.compile("(?i).*(uuid|guid|identifier).*");
  private static final Pattern NUMBER_SUFFIX = Pattern.compile(".*_(number|num|seq|no)$");
  private static final Pattern API_KEY = Pattern.compile("ak_(live|test)_[A-Za-z0-9]");
  private static final Pattern BEARER_VALUE = Pattern.compile("(?i)bearer\\s+[A-Za-z0-9._~+/-]");
  private static final Set<String> SECRET_EXAMPLE_KEYS =
      Set.of("authorization", "api_key", "secret", "token", "password");

  private static final Pattern TRACE_ID =
      Pattern.compile(
          "\\b(FR|NFR|CON|DP|DD|OQ|ADR|ARCH|CRIT|EC|DM|INT|REG|ASM|R\\d{2})-\\d+|\\bOKEI-\\d|§");
  private static final Pattern PROCESS_WORD = Pattern.compile("(?i)\\bstor(y|ies)\\b");
  private static final Pattern URL = Pattern.compile("(?i)\\b(?:https?|wss?)://([^/\\s'\"<>)]+)");
  private static final Pattern IP = Pattern.compile("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b");
  private static final Pattern EMAIL =
      Pattern.compile("[A-Za-z0-9._%+-]+@([A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+)");
  private static final Pattern PHONE = Pattern.compile("\\+\\d{8,15}");
  private static final Pattern CPF =
      Pattern.compile("\\b\\d{3}\\.\\d{3}\\.\\d{3}-\\d{2}\\b|\\b\\d{11}\\b");

  private ContractLint() {}

  // Identificadores

  /**
   * Todo identificador de recurso se chama {@code id}, no próprio recurso, ou {@code <recurso>_id},
   * e é {@code type: string}. Vale para propriedades, parâmetros de caminho e de consulta.
   */
  static List<String> identifiers(OpenApiContract contract) {
    Set<String> resources = resources(contract);
    List<String> problems = new ArrayList<>();
    ContractStructure.walk(
        contract.root(),
        "#",
        (location, node) -> {
          JsonNode properties = node.get("properties");
          if (properties == null || !properties.isObject() || location.endsWith("/properties")) {
            return;
          }
          String resource = node.path("x-resource").asString("");
          for (Map.Entry<String, JsonNode> property : properties.properties()) {
            String name = property.getKey();
            JsonNode schema = resolveQuietly(contract, property.getValue());
            String where = location + "/properties/" + name;
            problems.addAll(
                identifier(name, schema, resource.isEmpty() ? null : resource, resources, where));
          }
          if (!resource.isEmpty() && properties.has("id") && properties.has(resource + "_id")) {
            problems.add("two names for the id of " + resource + " at " + location);
          }
        });
    for (Operation operation : contract.operations()) {
      for (JsonNode reference : operation.parameters()) {
        JsonNode parameter = resolveQuietly(contract, reference);
        String in = parameter.path("in").asString("");
        if (!in.equals("path") && !in.equals("query")) {
          continue;
        }
        String name = parameter.path("name").asString("");
        String where = operation + " " + in + " parameter " + name;
        problems.addAll(
            identifier(
                name,
                resolveQuietly(contract, parameter.path("schema")),
                in.equals("path") ? "path" : null,
                resources,
                where));
      }
    }
    return problems.stream().distinct().toList();
  }

  private static List<String> identifier(
      String name, JsonNode schema, String owner, Set<String> resources, String where) {
    List<String> problems = new ArrayList<>();
    if (CAMEL_CASE_ID.matcher(name).matches()
        || ID_WORDS.matcher(name).matches()
        || NUMBER_SUFFIX.matcher(name).matches()) {
      problems.add("identifier must be id or <resource>_id: " + where);
      return problems;
    }
    boolean id = name.equals("id");
    boolean reference = name.endsWith("_id") && !NOT_RESOURCE_IDS.containsKey(name);
    if (id && owner == null) {
      problems.add("id outside a resource: " + where);
    }
    if (reference && !resources.contains(name.substring(0, name.length() - 3))) {
      problems.add("reference to an unknown resource: " + where);
    }
    if ((id || reference) && !"string".equals(schema.path("type").asString(""))) {
      problems.add("identifier must be type string: " + where);
    }
    return problems;
  }

  /** Nomes de recurso: os valores de {@code x-resource} dos esquemas. */
  static Set<String> resources(OpenApiContract contract) {
    Set<String> resources = new LinkedHashSet<>();
    for (JsonNode schema : contract.root().path("components").path("schemas")) {
      String resource = schema.path("x-resource").asString("");
      if (!resource.isEmpty()) {
        resources.add(resource);
      }
    }
    return resources;
  }

  // Link e token de assinatura

  /**
   * O {@code signing_url} aparece só nos esquemas da lista fixa, e cada um só na resposta da sua
   * operação; nenhum parâmetro, exemplo, descrição de outra operação nem propriedade com nome de
   * link ou token.
   */
  static List<String> signingLink(OpenApiContract contract) {
    List<String> problems = new ArrayList<>();
    ContractStructure.walk(
        contract.root(),
        "#",
        (location, node) -> {
          JsonNode properties = node.get("properties");
          if (properties == null || !properties.isObject() || location.endsWith("/properties")) {
            return;
          }
          if (properties.has(SIGNING_URL) && !allowedSigningUrlSchema(location)) {
            problems.add("signing_url outside the allowed schemas: " + location);
          }
          for (String name : LINK_OR_TOKEN_NAMES) {
            if (properties.has(name)) {
              problems.add("property named " + name + " at " + location);
            }
          }
        });
    for (Operation operation : contract.operations()) {
      String allowed = allowedSchemaOf(operation.operationId());
      Set<String> responses = new HashSet<>();
      for (Map.Entry<String, JsonNode> response : operation.node().path("responses").properties()) {
        responses.addAll(reachableSchemas(contract, response.getValue()));
      }
      Set<String> requests = new HashSet<>();
      requests.addAll(reachableSchemas(contract, operation.node().path("requestBody")));
      for (JsonNode parameter : operation.parameters()) {
        requests.addAll(reachableSchemas(contract, parameter));
        if (SIGNING_URL.equals(resolveQuietly(contract, parameter).path("name").asString(""))) {
          problems.add("parameter named signing_url in " + operation);
        }
      }
      for (String schema : SIGNING_URL_SCHEMAS.keySet()) {
        if (requests.contains(schema)) {
          problems.add(schema + " used in the request of " + operation);
        }
        if (responses.contains(schema) && !schema.equals(allowed)) {
          problems.add(schema + " used in the response of " + operation);
        }
      }
      if (allowed != null && !responses.contains(allowed)) {
        problems.add(operation + " does not answer with " + allowed);
      }
      String text =
          operation.node().path("description").asString("")
              + operation.node().path("summary").asString("");
      if (allowed == null && text.contains(SIGNING_URL)) {
        problems.add("description of " + operation + " mentions signing_url");
      }
    }
    examples(
        contract.root(),
        "#",
        (location, example) -> {
          if (example.toString().contains("\"" + SIGNING_URL + "\"")) {
            problems.add("example with signing_url at " + location);
          }
        });
    JsonNode reminder =
        contract.operations().stream()
            .filter(operation -> operation.operationId().equals("remindSigner"))
            .map(Operation::node)
            .findFirst()
            .orElse(null);
    if (reminder == null || !reminder.path("description").asString("").contains(REMINDER_NOTE)) {
      problems.add("the reminder does not say that it " + REMINDER_NOTE);
    }
    return problems;
  }

  private static String allowedSchemaOf(String operationId) {
    for (Map.Entry<String, String> entry : SIGNING_URL_SCHEMAS.entrySet()) {
      if (entry.getValue().equals(operationId)) {
        return entry.getKey();
      }
    }
    return null;
  }

  private static boolean allowedSigningUrlSchema(String location) {
    for (String schema : SIGNING_URL_SCHEMAS.keySet()) {
      if (location.equals("#/components/schemas/" + schema)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Nomes dos esquemas de {@code components/schemas} alcançáveis a partir do nó, por {@code $ref}.
   */
  static Set<String> reachableSchemas(OpenApiContract contract, JsonNode start) {
    Set<String> seen = new LinkedHashSet<>();
    Set<String> visited = new HashSet<>();
    Deque<JsonNode> pending = new ArrayDeque<>();
    pending.push(start);
    while (!pending.isEmpty()) {
      JsonNode node = pending.pop();
      ContractStructure.walk(
          node,
          "#",
          (location, object) -> {
            String reference = object.path("$ref").asString("");
            if (reference.isEmpty() || !visited.add(reference)) {
              return;
            }
            if (reference.startsWith(SCHEMAS)) {
              seen.add(reference.substring(SCHEMAS.length()));
            }
            contract.target(reference).ifPresent(pending::push);
          });
    }
    return seen;
  }

  // Segredos

  /**
   * Nenhuma sequência com o formato da chave de API no texto do contrato; nenhum exemplo com chave,
   * segredo, token, senha ou {@code Authorization} com valor.
   */
  static List<String> secrets(OpenApiContract contract, String text) {
    List<String> problems = new ArrayList<>();
    if (API_KEY.matcher(text).find() || API_KEY.matcher(contract.root().toString()).find()) {
      problems.add("text in the API key format");
    }
    examples(
        contract.root(),
        "#",
        (location, example) ->
            ContractStructure.walk(
                example,
                location,
                (inner, object) -> {
                  for (Map.Entry<String, JsonNode> entry : object.properties()) {
                    if (SECRET_EXAMPLE_KEYS.contains(entry.getKey().toLowerCase(Locale.ROOT))) {
                      problems.add("example with " + entry.getKey() + " at " + inner);
                    }
                  }
                }));
    examples(
        contract.root(),
        "#",
        (location, example) -> {
          if (BEARER_VALUE.matcher(example.toString()).find()) {
            problems.add("example with a Bearer value at " + location);
          }
        });
    return problems;
  }

  // Corpo de requisição

  /**
   * Todo objeto do esquema de corpo de requisição declara {@code additionalProperties: false}, ou
   * {@code unevaluatedProperties: false} quando usa {@code allOf}.
   */
  static List<String> closedRequestBodies(OpenApiContract contract) {
    List<String> problems = new ArrayList<>();
    for (Operation operation : contract.operations()) {
      JsonNode body = resolveQuietly(contract, operation.node().path("requestBody"));
      for (JsonNode media : body.path("content")) {
        checkClosed(
            contract, media.path("schema"), operation.toString(), new HashSet<>(), problems);
      }
    }
    return problems.stream().distinct().toList();
  }

  private static void checkClosed(
      OpenApiContract contract,
      JsonNode schema,
      String where,
      Set<String> visited,
      List<String> problems) {
    if (!schema.isObject()) {
      return;
    }
    String reference = schema.path("$ref").asString("");
    if (!reference.isEmpty()) {
      if (visited.add(reference)) {
        contract
            .target(reference)
            .ifPresent(target ->
                checkClosed(contract, target, where + " " + reference, visited, problems));
      }
      return;
    }
    boolean object = schema.has("properties") || "object".equals(schema.path("type").asString(""));
    if (object) {
      boolean closed =
          schema.has("allOf")
              ? schema.path("unevaluatedProperties").isBoolean()
                  && !schema.path("unevaluatedProperties").asBoolean()
              : schema.path("additionalProperties").isBoolean()
                  && !schema.path("additionalProperties").asBoolean();
      if (!closed) {
        problems.add("request body schema accepts undeclared fields: " + where);
      }
    }
    for (Map.Entry<String, JsonNode> property : schema.path("properties").properties()) {
      checkClosed(
          contract, property.getValue(), where + "/" + property.getKey(), visited, problems);
    }
    checkClosed(contract, schema.path("items"), where + "[]", visited, problems);
    for (String combinator : List.of("allOf", "anyOf", "oneOf")) {
      for (JsonNode member : schema.path(combinator)) {
        checkClosed(contract, member, where, visited, problems);
      }
    }
  }

  // Conteúdo público

  /**
   * O texto do contrato não traz identificador de rastreio, nome de processo interno, URL de host
   * real, endereço IP, e-mail fora de {@code example.com} e {@code .test}, telefone que não seja
   * fictício ({@code +5500...}) nem número com formato de CPF.
   */
  static List<String> publicContent(String text) {
    List<String> problems = new ArrayList<>();
    if (TRACE_ID.matcher(text).find()) {
      problems.add("internal trace identifier");
    }
    if (PROCESS_WORD.matcher(text).find()) {
      problems.add("internal process word");
    }
    Matcher url = URL.matcher(text);
    while (url.find()) {
      if (!fictitiousHost(url.group(1))) {
        problems.add("URL with a real host");
      }
    }
    if (IP.matcher(text).find()) {
      problems.add("IP address");
    }
    Matcher email = EMAIL.matcher(text);
    while (email.find()) {
      if (!fictitiousHost(email.group(1))) {
        problems.add("e-mail outside the fictitious domains");
      }
    }
    Matcher phone = PHONE.matcher(text);
    while (phone.find()) {
      if (!phone.group().startsWith("+5500")) {
        problems.add("phone number that is not fictitious");
      }
    }
    if (CPF.matcher(text).find()) {
      problems.add("number in the CPF format");
    }
    return problems.stream().distinct().toList();
  }

  /** Quantos termos da lista aparecem no texto, sem diferença de caixa. Nunca devolve o termo. */
  static long forbiddenTerms(String text, List<String> terms) {
    String lower = text.toLowerCase(Locale.ROOT);
    return terms.stream()
        .map(String::strip)
        .filter(term -> !term.isEmpty() && !term.startsWith("#"))
        .filter(term -> lower.contains(term.toLowerCase(Locale.ROOT)))
        .count();
  }

  private static boolean fictitiousHost(String host) {
    String lower = host.toLowerCase(Locale.ROOT);
    return lower.equals("example.com") || lower.endsWith(".example.com") || lower.endsWith(".test");
  }

  // Apoio

  /** Visita cada valor de {@code example} e cada valor dentro de {@code examples}. */
  static void examples(JsonNode root, String location, ContractStructure.Visitor visitor) {
    ContractStructure.walk(
        root,
        location,
        (where, node) -> {
          if (node.has("example")) {
            visitor.visit(where + "/example", node.get("example"));
          }
          if (node.has("examples")) {
            visitor.visit(where + "/examples", node.get("examples"));
          }
        });
  }

  private static JsonNode resolveQuietly(OpenApiContract contract, JsonNode node) {
    try {
      return contract.resolve(node);
    } catch (IllegalArgumentException error) {
      return node;
    }
  }
}
