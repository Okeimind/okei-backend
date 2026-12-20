package io.github.okeimind.testing;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Portas e nome do projeto do Compose do ambiente local, lidos da mesma fonte que o {@code
 * compose.yaml} e o perfil {@code local} usam.
 *
 * <p>Para cada porta, vale nesta ordem: a propriedade de sistema {@code okei.local.port.<nome>}, a
 * variável de ambiente {@code OKEI_PORT_<NOME>}, a mesma variável em {@code .okei-local/ports.env}
 * (gerado por {@code scripts/dev-ports.sh}) e, sem nenhuma delas, o padrão do {@code compose.yaml}.
 * O nome do projeto vem da variável de ambiente {@code COMPOSE_PROJECT_NAME}, do mesmo arquivo ou,
 * sem os dois, do nome do diretório do repositório normalizado como o Compose faz.
 *
 * <p>Este tipo é o único lugar dos testes com os números padrão das portas.
 */
public final class LocalPorts {

  /** Arquivo das portas, relativo à raiz do repositório. */
  public static final String FILE = ".okei-local/ports.env";

  public static final String PROJECT_VARIABLE = "COMPOSE_PROJECT_NAME";

  /** Porta publicada pelo Compose, com o serviço que a publica e o padrão do compose.yaml. */
  public enum Port {
    POSTGRES("postgres", 15432),
    KEYSTORE("postgres-keystore", 15433),
    S3("seaweedfs", 18333),
    SMTP("mailpit", 11025),
    MAILPIT("mailpit", 18025),
    TSA("okei-devtools", 18318),
    CRL("okei-devtools", 18319);

    private final String service;
    private final int defaultPort;

    Port(String service, int defaultPort) {
      this.service = service;
      this.defaultPort = defaultPort;
    }

    /** Serviço do compose.yaml que publica a porta. */
    public String service() {
      return service;
    }

    /** Padrão da variável no compose.yaml e no application-local.yml. */
    public int defaultPort() {
      return defaultPort;
    }

    /** Variável do compose.yaml, do ports.env e do application-local.yml. */
    public String variable() {
      return "OKEI_PORT_" + name();
    }

    /** Propriedade de sistema que passa à frente da variável. */
    public String property() {
      return "okei.local.port." + name().toLowerCase(Locale.ROOT);
    }
  }

  private static final Pattern DIGITS = Pattern.compile("\\d{1,5}");
  private static final Pattern NOT_IN_PROJECT_NAME = Pattern.compile("[^a-z0-9_-]");

  private final Map<Port, Integer> ports;
  private final String project;

  private LocalPorts(Map<Port, Integer> ports, String project) {
    this.ports = ports;
    this.project = project;
  }

  /**
   * Portas da raiz do repositório dada, com as propriedades de sistema e o ambiente do processo.
   */
  public static LocalPorts of(Path repositoryRoot) {
    return resolve(
        System::getProperty,
        System::getenv,
        readFile(repositoryRoot.resolve(FILE)),
        repositoryRoot);
  }

  /**
   * Resolve as portas e o projeto. Valor vazio conta como ausente. A mensagem de erro cita o nome
   * da variável, nunca o valor recebido.
   */
  public static LocalPorts resolve(
      Function<String, @Nullable String> properties,
      Function<String, @Nullable String> environment,
      Map<String, String> file,
      Path repositoryRoot) {
    Map<Port, Integer> ports = new EnumMap<>(Port.class);
    Map<Integer, Port> taken = new HashMap<>();
    for (Port port : Port.values()) {
      String value = first(properties.apply(port.property()), environment.apply(port.variable()));
      value = first(value, file.get(port.variable()));
      int number = value == null ? port.defaultPort() : parse(port, value);
      Port other = taken.putIfAbsent(number, port);
      if (other != null) {
        throw new IllegalArgumentException(
            other.variable() + " e " + port.variable() + " pedem a mesma porta");
      }
      ports.put(port, number);
    }
    String project = first(environment.apply(PROJECT_VARIABLE), file.get(PROJECT_VARIABLE));
    if (project == null) {
      Path name = repositoryRoot.toAbsolutePath().normalize().getFileName();
      project = normalizeProjectName(name == null ? "" : name.toString());
    }
    return new LocalPorts(ports, project);
  }

  /** Nome de projeto como o Compose o normaliza a partir do diretório. */
  public static String normalizeProjectName(String name) {
    String kept = NOT_IN_PROJECT_NAME.matcher(name.toLowerCase(Locale.ROOT)).replaceAll("");
    return kept.replaceFirst("^[_-]+", "");
  }

  /** Variáveis do arquivo, sem comentário nem linha vazia; arquivo ausente dá mapa vazio. */
  public static Map<String, String> readFile(Path file) {
    Map<String, String> values = new HashMap<>();
    if (!Files.isRegularFile(file)) {
      return values;
    }
    try {
      for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
        String entry = line.strip();
        int equals = entry.indexOf('=');
        if (!entry.isEmpty() && !entry.startsWith("#") && equals > 0) {
          values.put(entry.substring(0, equals).strip(), entry.substring(equals + 1).strip());
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("não foi possível ler " + FILE, e);
    }
    return values;
  }

  private static @Nullable String first(@Nullable String value, @Nullable String fallback) {
    return value != null && !value.isBlank() ? value.strip() : blankToNull(fallback);
  }

  private static @Nullable String blankToNull(@Nullable String value) {
    return value != null && !value.isBlank() ? value.strip() : null;
  }

  private static int parse(Port port, String value) {
    if (DIGITS.matcher(value).matches()) {
      int number = Integer.parseInt(value);
      if (number >= 1 && number <= 65535) {
        return number;
      }
    }
    throw new IllegalArgumentException(
        port.variable() + " (ou " + port.property() + ") precisa ser uma porta de 1 a 65535");
  }

  public int port(Port port) {
    return ports.get(port);
  }

  /** Nome do projeto do Compose que deve publicar as portas. */
  public String project() {
    return project;
  }

  /** Endereço {@code http://localhost:<porta>} da porta, sem barra no fim. */
  public String localhostUrl(Port port) {
    return "http://localhost:" + port(port);
  }

  /** Variáveis e valores resolvidos, para entregar ao contexto do Spring do perfil local. */
  public Map<String, String> asVariables() {
    Map<String, String> variables = new HashMap<>();
    ports.forEach((port, number) -> variables.put(port.variable(), String.valueOf(number)));
    return variables;
  }
}
