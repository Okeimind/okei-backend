package io.github.okeimind.api.contract;

import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.events.AliasEvent;
import org.yaml.snakeyaml.events.Event;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Contrato OpenAPI lido do YAML: a árvore, as operações e a resolução de {@code $ref} local. As
 * iscas dos testes trabalham sobre uma cópia ({@link #copy()}).
 */
public final class OpenApiContract {

  /** Caminho do contrato, relativo à raiz do repositório. */
  static final String LOCATION = "docs/api/openapi.yaml";

  /** Prefixo do servidor: a única entrada de {@code servers}. */
  static final String SERVER = "/v1";

  static final Set<String> METHODS =
      Set.of("get", "put", "post", "delete", "options", "head", "patch", "trace");

  private static final YAMLMapper YAML =
      YAMLMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

  private final String text;
  private final ObjectNode root;

  private OpenApiContract(String text, ObjectNode root) {
    this.text = text;
    this.root = root;
  }

  /** O contrato do repositório. */
  public static OpenApiContract load() {
    Path file = repositoryRoot().resolve(LOCATION);
    try {
      return parse(Files.readString(file, StandardCharsets.UTF_8));
    } catch (IOException error) {
      throw new UncheckedIOException(error);
    }
  }

  /**
   * Lê o YAML em dois passos. O SnakeYAML recusa a chave repetida, o aninhamento fundo e o excesso
   * de aliases, com os limites padrão dele. O Jackson monta a árvore, mas lê um alias como texto, e
   * por isso o contrato não usa nenhum: o que se repete vira componente e entra por {@code $ref}.
   */
  static OpenApiContract parse(String yaml) {
    LoaderOptions limits = new LoaderOptions();
    limits.setAllowDuplicateKeys(false);
    Yaml reader = new Yaml(new SafeConstructor(limits));
    reader.load(yaml);
    for (Event event : reader.parse(new StringReader(yaml))) {
      if (event instanceof AliasEvent) {
        throw new IllegalArgumentException("the contract uses a YAML alias; use $ref");
      }
    }
    JsonNode tree = YAML.readTree(yaml);
    if (!(tree instanceof ObjectNode object)) {
      throw new IllegalArgumentException("the contract is not a YAML object");
    }
    return new OpenApiContract(yaml, object);
  }

  /** Raiz do repositório: o diretório pai do módulo em que o teste roda. */
  static Path repositoryRoot() {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    return module.toAbsolutePath().getParent();
  }

  /** Cópia independente, para a isca alterar sem mexer no original. */
  public OpenApiContract copy() {
    return new OpenApiContract(text, root.deepCopy());
  }

  /** Texto do YAML lido. A cópia guarda o texto do original. */
  String text() {
    return text;
  }

  public ObjectNode root() {
    return root;
  }

  /** Operação pelo {@code operationId}. */
  Operation operation(String operationId) {
    return operations().stream()
        .filter(operation -> operation.operationId().equals(operationId))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("no operation " + operationId));
  }

  /** Todas as operações, na ordem do contrato. */
  public List<Operation> operations() {
    return operationsOf(root);
  }

  /** Todas as operações da árvore de um contrato. */
  static List<Operation> operationsOf(JsonNode root) {
    List<Operation> operations = new ArrayList<>();
    JsonNode paths = root.path("paths");
    for (Map.Entry<String, JsonNode> path : paths.properties()) {
      for (Map.Entry<String, JsonNode> entry : path.getValue().properties()) {
        if (METHODS.contains(entry.getKey())) {
          operations.add(
              new Operation(
                  entry.getKey().toUpperCase(Locale.ROOT),
                  path.getKey(),
                  (ObjectNode) entry.getValue(),
                  (ObjectNode) path.getValue()));
        }
      }
    }
    return operations;
  }

  /** O nó apontado por um {@code $ref} local, ou vazio quando a referência não resolve. */
  Optional<JsonNode> target(String reference) {
    if (!reference.startsWith("#/")) {
      return Optional.empty();
    }
    JsonNode node = root.at(reference.substring(1));
    return node.isMissingNode() ? Optional.empty() : Optional.of(node);
  }

  /** O próprio nó, ou o nó apontado pelo {@code $ref} dele, seguindo referências em cadeia. */
  public JsonNode resolve(JsonNode node) {
    JsonNode current = node;
    for (int hops = 0; hops < 16 && current.has("$ref"); hops++) {
      String reference = current.get("$ref").asString();
      current =
          target(reference)
              .orElseThrow(() -> new IllegalArgumentException("unresolved reference " + reference));
    }
    return current;
  }

  /**
   * Uma operação: método em maiúsculas, caminho do contrato (relativo ao servidor) e os nós da
   * operação e do caminho.
   */
  public record Operation(String method, String path, ObjectNode node, ObjectNode pathItem) {

    public String operationId() {
      return node.path("operationId").asString("");
    }

    /** Caminho completo, com o prefixo do servidor, como o Spring MVC registra. */
    public String route() {
      return SERVER + path;
    }

    /** {@code planned}, {@code implemented} ou o valor que estiver lá; ausente vale implemented. */
    String availability() {
      JsonNode marker = node.get("x-availability");
      return marker == null ? "implemented" : marker.asString(marker.toString());
    }

    boolean planned() {
      return availability().equals("planned");
    }

    /** Parâmetros da operação e do caminho, como nós ainda sem resolver. */
    public List<JsonNode> parameters() {
      List<JsonNode> parameters = new ArrayList<>();
      pathItem.path("parameters").forEach(parameters::add);
      node.path("parameters").forEach(parameters::add);
      return parameters;
    }

    @Override
    public String toString() {
      return method + " " + route() + " (" + operationId() + ")";
    }
  }
}
