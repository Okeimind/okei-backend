package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.testing.LocalPorts;
import io.github.okeimind.testing.LocalPorts.Port;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Arquivos do ambiente local no repositório: nenhuma credencial versionada, o {@code .env.example}
 * só com nomes, os scripts de credenciais e de portas, e as portas do {@code compose.yaml} só em
 * {@code 127.0.0.1}, cada uma na variável dela, com o padrão do {@link LocalPorts}.
 */
class LocalEnvironmentFilesTest {

  static final Path ROOT =
      Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
          .toAbsolutePath()
          .getParent();

  private static final Path LOCAL_PROFILE_YML =
      ROOT.resolve("okei-platform/src/main/resources/application-local.yml");

  private static final Pattern SENSITIVE_KEY =
      Pattern.compile("(?i).*(password|secret|access[-_]?key|token).*");

  /** Atribuição de variável sensível dentro de um texto, como {@code export X_PASSWORD="..."}. */
  private static final Pattern SENSITIVE_ASSIGNMENT =
      Pattern.compile(
          "(?i)\\b([A-Z0-9_]*(?:PASSWORD|SECRET|ACCESS_KEY|TOKEN)[A-Z0-9_]*)\\s*[=:]\\s*\"?([^\\s\"]*)");

  /** Marcador, com padrão opcional; o padrão pode ser outro marcador, sem valor literal. */
  private static final Pattern PLACEHOLDER =
      Pattern.compile("\\$\\{[A-Za-z0-9_.:-]+(:\\$\\{[A-Za-z0-9_.:-]+})?}");

  private static final Pattern OKEI_VARIABLE = Pattern.compile("\\bOKEI_[A-Z0-9_]+");

  /**
   * Porta publicada na forma {@code 127.0.0.1:${OKEI_PORT_<NOME>:-<padrão>}:<porta do contêiner>}.
   */
  private static final Pattern PUBLISHED_PORT =
      Pattern.compile("127\\.0\\.0\\.1:\\$\\{(OKEI_PORT_[A-Z0-9_]+):-([0-9]+)}:(.+)");

  /** Variáveis do ports.env: o nome do projeto e as portas, nada além. */
  private static final Pattern PORTS_FILE_LINE =
      Pattern.compile("(COMPOSE_PROJECT_NAME=[a-z0-9][a-z0-9_-]*|OKEI_PORT_[A-Z0-9_]+=[0-9]{1,5})");

  @TempDir Path copy;

  private static Object yaml(Path file) throws IOException {
    try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
      return new Yaml(new SafeConstructor(new LoaderOptions())).load(reader);
    }
  }

  /** Documentos de um arquivo YAML, separados por {@code ---}. */
  private static List<Object> documents(Path file) throws IOException {
    List<Object> documents = new ArrayList<>();
    try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
      new Yaml(new SafeConstructor(new LoaderOptions())).loadAll(reader).forEach(documents::add);
    }
    return documents;
  }

  /** Percorre o YAML e devolve cada par chave e valor escalar, com o caminho da chave. */
  private static Map<String, Object> scalars(Object node, String path, Map<String, Object> out) {
    if (node instanceof Map<?, ?> map) {
      map.forEach((key, value) -> scalars(value, path + "." + key, out));
    } else if (node instanceof List<?> list) {
      for (int i = 0; i < list.size(); i++) {
        scalars(list.get(i), path + "[" + i + "]", out);
      }
    } else if (node != null) {
      out.put(path, node);
    }
    return out;
  }

  /** Valores do perfil {@code local}; de uma chave repetida, vale o primeiro documento. */
  private static Map<String, Object> localProfile() throws IOException {
    Map<String, Object> profile = new LinkedHashMap<>();
    for (Object document : documents(LOCAL_PROFILE_YML)) {
      scalars(document, "", new LinkedHashMap<>()).forEach(profile::putIfAbsent);
    }
    return profile;
  }

  private static List<String> literalSecretsIn(Object yaml) {
    List<String> problems = new ArrayList<>();
    scalars(yaml, "", new LinkedHashMap<>())
        .forEach((path, value) -> {
          String key = path.substring(path.lastIndexOf('.') + 1).replaceAll("\\[\\d+]$", "");
          String text = String.valueOf(value);
          if (SENSITIVE_KEY.matcher(key).matches() && !PLACEHOLDER.matcher(text).matches()) {
            problems.add(path + " = " + text);
          }
          Matcher assignment = SENSITIVE_ASSIGNMENT.matcher(text);
          while (assignment.find()) {
            if (!assignment.group(2).startsWith("$")) {
              problems.add(path + ": " + assignment.group(1) + " com valor literal");
            }
          }
        });
    return problems;
  }

  private static Map<String, Object> services() throws IOException {
    @SuppressWarnings("unchecked")
    Map<String, Object> compose = (Map<String, Object>) yaml(ROOT.resolve("compose.yaml"));
    @SuppressWarnings("unchecked")
    Map<String, Object> services = (Map<String, Object>) compose.get("services");
    return services;
  }

  static int exec(Path directory, String... command) throws Exception {
    Process process =
        new ProcessBuilder(command)
            .directory(directory.toFile())
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start();
    assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
    return process.exitValue();
  }

  private static String serviceEnvFile(String service) {
    return ".okei-local/compose/" + service + ".env";
  }

  private static List<String> envFiles(Object service) {
    Object envFile = ((Map<?, ?>) service).get("env_file");
    List<?> entries = envFile instanceof List<?> list ? list : List.of(envFile);
    return entries.stream()
        .map(entry -> entry instanceof Map<?, ?> longSyntax ? longSyntax.get("path") : entry)
        .map(String::valueOf)
        .toList();
  }

  static Map<String, String> envValues(Path file) throws IOException {
    Map<String, String> values = new TreeMap<>();
    for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
      if (!line.isBlank() && !line.startsWith("#")) {
        values.put(line.substring(0, line.indexOf('=')), line.substring(line.indexOf('=') + 1));
      }
    }
    return values;
  }

  /**
   * Variáveis {@code OKEI_*} que o serviço lê: as citadas na definição dele e nos scripts do
   * repositório que ele monta, menos as que a própria definição fixa em {@code environment}.
   */
  private static Set<String> variablesUsedBy(Object service) throws IOException {
    Map<?, ?> definition = (Map<?, ?>) service;
    StringBuilder text = new StringBuilder();
    scalars(service, "", new LinkedHashMap<>()).values().forEach(v -> text.append(v).append('\n'));
    if (definition.get("volumes") instanceof List<?> volumes) {
      for (Object volume : volumes) {
        if (volume instanceof Map<?, ?> bind && "bind".equals(bind.get("type"))) {
          Path source = ROOT.resolve(String.valueOf(bind.get("source"))).normalize();
          if (Files.isRegularFile(source)) {
            text.append(Files.readString(source, StandardCharsets.UTF_8));
          }
        }
      }
    }
    Set<String> names = new TreeSet<>();
    Matcher matcher = OKEI_VARIABLE.matcher(text);
    while (matcher.find()) {
      names.add(matcher.group());
    }
    if (definition.get("environment") instanceof Map<?, ?> fixed) {
      fixed.keySet().forEach(names::remove);
    }
    // As portas são lidas pelo próprio Compose, ao montar o mapeamento, e não pelo contêiner.
    names.removeIf(name -> name.startsWith("OKEI_PORT_"));
    return names;
  }

  private static List<String> envKeys(Path file) throws IOException {
    return Files.readAllLines(file, StandardCharsets.UTF_8).stream()
        .map(String::strip)
        .filter(line -> !line.isEmpty() && !line.startsWith("#"))
        .map(line -> line.substring(0, line.indexOf('=')))
        .toList();
  }

  @Test
  void localDirectoryIsIgnoredAndTheExampleIsNot() throws Exception {
    assertThat(Files.readAllLines(ROOT.resolve(".gitignore"))).contains(".okei-local/");
    if (Files.exists(ROOT.resolve(".git"))) {
      assertThat(exec(ROOT, "git", "check-ignore", "-q", ".okei-local/compose.env")).isZero();
      assertThat(exec(ROOT, "git", "check-ignore", "-q", ".env.example")).isEqualTo(1);
    }
  }

  @Test
  void envExampleHasOnlyNamesWithEmptyValues() throws Exception {
    List<String> lines =
        Files.readAllLines(ROOT.resolve(".env.example"), StandardCharsets.UTF_8).stream()
            .map(String::strip)
            .filter(line -> !line.isEmpty() && !line.startsWith("#"))
            .toList();

    assertThat(lines).isNotEmpty().allMatch(line -> line.matches("[A-Z][A-Z0-9_]*="));
  }

  @Test
  void composeAndLocalProfileHaveNoLiteralSecret() throws Exception {
    assertThat(literalSecretsIn(yaml(ROOT.resolve("compose.yaml")))).isEmpty();
    List<Object> profile = documents(LOCAL_PROFILE_YML);
    assertThat(profile).hasSizeGreaterThan(1);
    assertThat(literalSecretsIn(profile)).isEmpty();
  }

  @Test
  void secretCheckFindsLiteralValues() {
    Map<String, Object> bait =
        Map.of(
            "environment", Map.of("POSTGRES_PASSWORD", "dev"),
            "datasource", Map.of("password", "${OKEI_DB_API_PASSWORD}"),
            "command", List.of("export POSTGRES_PASSWORD=\"literal\"; exec postgres"),
            "entrypoint", List.of("export POSTGRES_PASSWORD=\"$$OKEI_DB_ADMIN_PASSWORD\""));

    assertThat(literalSecretsIn(bait))
        .hasSize(2)
        .anyMatch(problem -> problem.startsWith(".environment.POSTGRES_PASSWORD"))
        .anyMatch(problem -> problem.contains("command"));
  }

  @Test
  void composeReadsCredentialsOnlyFromTheServiceFileInTheLocalDirectory() throws Exception {
    services()
        .forEach((name, definition) -> {
          Object envFile = ((Map<?, ?>) definition).get("env_file");
          if (envFile != null) {
            assertThat(envFiles(definition)).as(name).containsExactly(serviceEnvFile(name));
          }
        });
  }

  @Test
  void everyServiceReceivesOnlyTheVariablesItUses() throws Exception {
    Path scripts = Files.createDirectories(copy.resolve("scripts"));
    Files.copy(ROOT.resolve("scripts/dev-credentials.sh"), scripts.resolve("dev-credentials.sh"));
    assertThat(exec(copy, "bash", "scripts/dev-credentials.sh")).isZero();
    Map<String, String> all = envValues(copy.resolve(".okei-local/compose.env"));

    Map<String, Set<String>> received = new TreeMap<>();
    Map<String, Set<String>> used = new TreeMap<>();
    for (Map.Entry<String, Object> service : services().entrySet()) {
      if (((Map<?, ?>) service.getValue()).get("env_file") == null) {
        continue;
      }
      Path file = copy.resolve(serviceEnvFile(service.getKey()));
      Map<String, String> values = envValues(file);
      assertThat(all).as(service.getKey()).containsAllEntriesOf(values);
      assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
          .isEqualTo("rw-------");
      received.put(service.getKey(), values.keySet());
      used.put(service.getKey(), variablesUsedBy(service.getValue()));
    }

    assertThat(received).isNotEmpty().isEqualTo(used);
    assertThat(received.values().stream().flatMap(Set::stream))
        .containsExactlyInAnyOrderElementsOf(all.keySet());
  }

  @Test
  void serviceFilesAreRebuiltFromAnExistingCredentialsFile() throws Exception {
    Path scripts = Files.createDirectories(copy.resolve("scripts"));
    Files.copy(ROOT.resolve("scripts/dev-credentials.sh"), scripts.resolve("dev-credentials.sh"));
    assertThat(exec(copy, "bash", "scripts/dev-credentials.sh")).isZero();
    String credentials = Files.readString(copy.resolve(".okei-local/compose.env"));
    Path seaweedfs = copy.resolve(serviceEnvFile("seaweedfs"));
    Files.delete(seaweedfs);

    assertThat(exec(copy, "bash", "scripts/dev-credentials.sh")).isZero();

    assertThat(Files.readString(copy.resolve(".okei-local/compose.env"))).isEqualTo(credentials);
    assertThat(envValues(seaweedfs)).containsOnlyKeys("OKEI_S3_ACCESS_KEY", "OKEI_S3_SECRET_KEY");
  }

  @Test
  void anExistingCredentialsFileOnlyGainsTheMissingVariables() throws Exception {
    Path scripts = Files.createDirectories(copy.resolve("scripts"));
    Files.copy(ROOT.resolve("scripts/dev-credentials.sh"), scripts.resolve("dev-credentials.sh"));
    assertThat(exec(copy, "bash", "scripts/dev-credentials.sh")).isZero();
    Path generated = copy.resolve(".okei-local/compose.env");
    Map<String, String> before = envValues(generated);
    List<String> older =
        Files.readAllLines(generated).stream()
            .filter(line -> !line.startsWith("OKEI_KEYSTORE_DB_APP_PASSWORD="))
            .filter(line -> !line.startsWith("OKEI_KEYSTORE_DB_MIGRATOR_PASSWORD="))
            .toList();
    Files.write(generated, older);

    assertThat(exec(copy, "bash", "scripts/dev-credentials.sh")).isZero();

    Map<String, String> after = envValues(generated);
    assertThat(after.keySet()).isEqualTo(before.keySet());
    before.forEach((name, value) -> {
      if (!name.startsWith("OKEI_KEYSTORE_DB_APP")
          && !name.startsWith("OKEI_KEYSTORE_DB_MIGRATOR")) {
        assertThat(after.get(name)).as(name).isEqualTo(value);
      }
    });
    assertThat(after.get("OKEI_KEYSTORE_DB_APP_PASSWORD")).matches("[A-Za-z0-9]{32}");
    assertThat(envValues(copy.resolve(serviceEnvFile("postgres-keystore"))))
        .containsOnlyKeys(
            "OKEI_KEYSTORE_DB_ADMIN_PASSWORD",
            "OKEI_KEYSTORE_DB_MIGRATOR_PASSWORD",
            "OKEI_KEYSTORE_DB_APP_PASSWORD",
            "OKEI_KEYSTORE_DB_MAINTAINER_PASSWORD");
  }

  @Test
  void masterKeyIsGeneratedOnceWithOwnerOnlyPermissionsAndStaysOutOfTheServiceFiles()
      throws Exception {
    Path scripts = Files.createDirectories(copy.resolve("scripts"));
    Files.copy(ROOT.resolve("scripts/dev-credentials.sh"), scripts.resolve("dev-credentials.sh"));
    Path master = copy.resolve(".okei-local/kms/master.key");

    assertThat(exec(copy, "bash", "scripts/dev-credentials.sh")).isZero();

    byte[] key = Files.readAllBytes(master);
    assertThat(key).hasSize(32);
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(master)))
        .isEqualTo("rw-------");
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(master.getParent())))
        .isEqualTo("rwx------");
    try (var leftovers = Files.list(master.getParent())) {
      assertThat(leftovers).containsExactly(master);
    }

    assertThat(exec(copy, "bash", "scripts/dev-credentials.sh")).isZero();
    assertThat(Files.readAllBytes(master)).isEqualTo(key);
    assertThat(exec(copy, "bash", "scripts/dev-credentials.sh", "--force")).isZero();
    assertThat(Files.readAllBytes(master)).isEqualTo(key);

    List<String> forms =
        List.of(
            java.util.HexFormat.of().formatHex(key),
            java.util.HexFormat.of().withUpperCase().formatHex(key),
            java.util.Base64.getEncoder().encodeToString(key),
            new String(key, StandardCharsets.ISO_8859_1));
    List<Path> envFiles = new ArrayList<>();
    envFiles.add(copy.resolve(".okei-local/compose.env"));
    for (String directory : List.of("compose", "roles")) {
      try (var files = Files.list(copy.resolve(".okei-local").resolve(directory))) {
        files.forEach(envFiles::add);
      }
    }
    for (Path file : envFiles) {
      String text = Files.readString(file, StandardCharsets.ISO_8859_1);
      assertThat(text).as(file.getFileName().toString()).doesNotContain(forms);
      assertThat(text).as(file.getFileName().toString()).doesNotContainIgnoringCase("master");
    }
    assertThat(Files.readString(ROOT.resolve("compose.yaml"))).doesNotContain("kms");
  }

  @Test
  void everyPublishedPortIsBoundToLoopback() throws Exception {
    List<String> ports = new ArrayList<>();
    services()
        .forEach((name, definition) -> {
          Object list = ((Map<?, ?>) definition).get("ports");
          if (list instanceof List<?> entries) {
            for (Object entry : entries) {
              if (entry instanceof Map<?, ?> longSyntax) {
                ports.add(
                    name + " " + longSyntax.get("host_ip") + ":" + longSyntax.get("published"));
              } else {
                ports.add(name + " " + entry);
              }
            }
          }
        });

    assertThat(ports)
        .isNotEmpty()
        .allSatisfy(
            port -> assertThat(port.substring(port.indexOf(' ') + 1)).startsWith("127.0.0.1:"));
  }

  @Test
  void localS3HasABucketForEveryTenantEnvironmentAndDataClass() throws Exception {
    Map<?, ?> environment =
        (Map<?, ?>) ((Map<?, ?>) services().get("seaweedfs")).get("environment");
    List<String> expected = new ArrayList<>();
    for (String tenantEnvironment : List.of("production", "sandbox")) {
      for (String dataClass : List.of("documents", "manifests", "evidence-images", "anchors")) {
        expected.add("okei-" + tenantEnvironment + "-" + dataClass);
      }
    }

    assertThat(String.valueOf(environment.get("OKEI_S3_BUCKETS")).strip().split(","))
        .containsExactlyInAnyOrderElementsOf(expected);
  }

  @Test
  void localStorageRoutesComeOnlyFromTheLocalProfileAndPointToTheComposeBuckets() throws Exception {
    Path resources = ROOT.resolve("okei-platform/src/main/resources");
    try (var files = Files.list(resources)) {
      for (Path config : files.filter(f -> f.getFileName().toString().endsWith(".yml")).toList()) {
        String name = config.getFileName().toString();
        Map<String, String> withLocalLocation = new LinkedHashMap<>();
        for (Object document : documents(config)) {
          scalars(document, "", new LinkedHashMap<>()).entrySet().stream()
              .filter(entry -> String.valueOf(entry.getValue()).contains("db/local"))
              .forEach(entry ->
                  withLocalLocation.merge(
                      entry.getKey(), String.valueOf(entry.getValue()), (a, b) -> a + " e " + b));
        }
        if (name.equals("application-local.yml")) {
          assertThat(withLocalLocation)
              .as(name)
              .isEqualTo(
                  Map.of(".spring.flyway.locations", "classpath:db/migration,classpath:db/local"));
        } else {
          assertThat(withLocalLocation).as(name).isEmpty();
        }
      }
    }
    try (var migrations = Files.list(resources.resolve("db/migration"))) {
      for (Path migration : migrations.toList()) {
        assertThat(Files.readString(migration))
            .as(migration.getFileName().toString())
            .doesNotContainIgnoringCase("INSERT INTO public.storage_location");
      }
    }

    String routes = Files.readString(resources.resolve("db/local/afterMigrate.sql"));
    List<String> buckets = new ArrayList<>();
    Matcher bucket = Pattern.compile("'(okei-[a-z-]+)', '(production|sandbox)'").matcher(routes);
    while (bucket.find()) {
      buckets.add(bucket.group(1));
    }
    Map<?, ?> seaweedfs = (Map<?, ?>) services().get("seaweedfs");
    Object composeBuckets = ((Map<?, ?>) seaweedfs.get("environment")).get("OKEI_S3_BUCKETS");
    assertThat(buckets)
        .containsExactlyInAnyOrder(String.valueOf(composeBuckets).strip().split(","));
    String publishedS3Port = String.valueOf(((List<?>) seaweedfs.get("ports")).getFirst());
    String s3Port = "${" + Port.S3.variable() + ":-" + Port.S3.defaultPort() + "}";
    assertThat(publishedS3Port).startsWith("127.0.0.1:" + s3Port + ":");
    assertThat(routes).doesNotContain("http://").contains("'${okei_s3_endpoint}'");
    Map<String, Object> profile = localProfile();
    assertThat(profile.get(".spring.flyway.placeholders.[okei_s3_endpoint]"))
        .isEqualTo("http://localhost:${" + Port.S3.variable() + ":" + Port.S3.defaultPort() + "}");
  }

  @Test
  void everyImageHasAFixedTag() throws Exception {
    services()
        .forEach((name, definition) -> {
          String image = String.valueOf(((Map<?, ?>) definition).get("image"));
          assertThat(image).as(name).contains(":").doesNotEndWith(":latest");
          assertThat(image).as(name).doesNotContainIgnoringCase("minio");
        });
  }

  @Test
  void credentialsScriptGeneratesEveryVariableOfTheExampleOnce() throws Exception {
    Path scripts = Files.createDirectories(copy.resolve("scripts"));
    Files.copy(ROOT.resolve("scripts/dev-credentials.sh"), scripts.resolve("dev-credentials.sh"));
    Path generated = copy.resolve(".okei-local/compose.env");

    assertThat(exec(copy, "bash", "scripts/dev-credentials.sh")).isZero();

    assertThat(envKeys(generated))
        .containsExactlyInAnyOrderElementsOf(
            envKeys(ROOT.resolve(".env.example")).stream()
                .filter(name -> !name.startsWith("OKEI_PORT_"))
                .filter(name -> !name.equals(LocalPorts.PROJECT_VARIABLE))
                .toList());
    List<String> values =
        Files.readAllLines(generated).stream()
            .filter(line -> !line.startsWith("#") && line.contains("="))
            .map(line -> line.substring(line.indexOf('=') + 1))
            .toList();
    assertThat(values).doesNotHaveDuplicates().allMatch(value -> value.matches("[A-Za-z0-9]{20,}"));
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(generated)))
        .isEqualTo("rw-------");
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(generated.getParent())))
        .isEqualTo("rwx------");

    String first = Files.readString(generated);
    assertThat(exec(copy, "bash", "scripts/dev-credentials.sh")).isZero();
    assertThat(Files.readString(generated)).isEqualTo(first);

    assertThat(exec(copy, "bash", "scripts/dev-credentials.sh", "--force")).isZero();
    assertThat(Files.readString(generated)).isNotEqualTo(first);

    assertThat(exec(copy, "bash", "scripts/dev-credentials.sh", "--dir")).isEqualTo(2);
  }

  // okei.environment fora dos arquivos do artefato

  private static final Path MAIN_RESOURCES = ROOT.resolve("okei-platform/src/main/resources");

  /**
   * Arquivos {@code application*} do diretório que definem {@code okei.environment}, em YAML
   * aninhado, em chave com ponto ou em {@code .properties}.
   */
  private static List<String> filesDefiningTheEnvironment(Path directory) throws IOException {
    List<String> found = new ArrayList<>();
    try (var files = Files.list(directory)) {
      for (Path file : files.sorted().toList()) {
        String name = file.getFileName().toString();
        if (!name.startsWith("application")) {
          continue;
        }
        Set<String> keys = new TreeSet<>();
        if (name.endsWith(".yml") || name.endsWith(".yaml")) {
          try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            for (Object document :
                new Yaml(new SafeConstructor(new LoaderOptions())).loadAll(reader)) {
              scalars(document, "", new LinkedHashMap<>()).keySet().stream()
                  .map(path -> path.substring(1))
                  .forEach(keys::add);
            }
          }
        } else if (name.endsWith(".properties")) {
          java.util.Properties properties = new java.util.Properties();
          try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
          }
          keys.addAll(properties.stringPropertyNames());
        }
        if (keys.stream().anyMatch(key -> key.equalsIgnoreCase("okei.environment"))) {
          found.add(name);
        }
      }
    }
    return found;
  }

  @Test
  void noApplicationFileOfTheArtifactDefinesTheEnvironment() throws Exception {
    assertThat(filesDefiningTheEnvironment(MAIN_RESOURCES)).isEmpty();
    assertThat(MAIN_RESOURCES.resolve("application-local.yml")).exists();
  }

  @Test
  void environmentCheckFindsTheBaitInEveryForm() throws Exception {
    Path bait = Files.createDirectories(copy.resolve("bait"));
    Files.writeString(bait.resolve("application-nested.yml"), "okei:\n  environment: local\n");
    Files.writeString(bait.resolve("application-dotted.yml"), "okei.environment: local\n");
    Files.writeString(
        bait.resolve("application-second.yml"),
        "spring:\n  main:\n    banner-mode: off\n---\n" + "okei:\n  environment: local\n");
    Files.writeString(bait.resolve("application-flat.properties"), "okei.environment=local\n");
    Files.writeString(bait.resolve("application-clean.yml"), "okei:\n  role: api\n");
    Files.writeString(bait.resolve("other.yml"), "okei:\n  environment: local\n");

    assertThat(filesDefiningTheEnvironment(bait))
        .containsExactly(
            "application-dotted.yml",
            "application-flat.properties",
            "application-nested.yml",
            "application-second.yml");
  }

  @Test
  void credentialsScriptDoesNotWriteTheEnvironment() throws Exception {
    Path scripts = Files.createDirectories(copy.resolve("scripts"));
    Files.copy(ROOT.resolve("scripts/dev-credentials.sh"), scripts.resolve("dev-credentials.sh"));

    assertThat(exec(copy, "bash", "scripts/dev-credentials.sh")).isZero();

    try (var generated = Files.walk(copy.resolve(".okei-local"))) {
      for (Path file : generated.filter(Files::isRegularFile).toList()) {
        if (file.getFileName().toString().endsWith(".env")) {
          assertThat(Files.readString(file))
              .as(file.getFileName().toString())
              .doesNotContainIgnoringCase("OKEI_ENVIRONMENT")
              .doesNotContainIgnoringCase("okei.environment");
        }
      }
    }
    assertThat(envKeys(ROOT.resolve(".env.example"))).doesNotContain("OKEI_ENVIRONMENT");
  }

  // Portas por variável no compose.yaml

  /** Entradas de porta de cada serviço, como {@code serviço entrada}, na ordem do arquivo. */
  private static List<String> publishedPorts(Map<String, Object> services) {
    List<String> ports = new ArrayList<>();
    services.forEach((name, definition) -> {
      Object list = ((Map<?, ?>) definition).get("ports");
      if (list instanceof List<?> entries) {
        for (Object entry : entries) {
          ports.add(name + " " + (entry instanceof Map<?, ?> ? "forma longa " + entry : entry));
        }
      }
    });
    return ports;
  }

  /**
   * Problemas das portas publicadas: entrada fora da forma {@code 127.0.0.1:${VAR:-padrão}:porta},
   * variável que não é a da porta, padrão diferente do de hoje, LCR com porta do contêiner fixa,
   * porta do contêiner com variável fora da LCR e porta que falta.
   */
  private static List<String> portProblems(Map<String, Object> services) {
    List<String> problems = new ArrayList<>();
    Map<String, Port> byVariable = new LinkedHashMap<>();
    for (Port port : Port.values()) {
      byVariable.put(port.variable(), port);
    }
    Set<Port> seen = new TreeSet<>();
    for (String entry : publishedPorts(services)) {
      String service = entry.substring(0, entry.indexOf(' '));
      Matcher matcher = PUBLISHED_PORT.matcher(entry.substring(entry.indexOf(' ') + 1));
      if (!matcher.matches()) {
        problems.add(entry + ": fora da forma 127.0.0.1:${OKEI_PORT_<NOME>:-<padrão>}:<porta>");
        continue;
      }
      Port port = byVariable.get(matcher.group(1));
      if (port == null || !port.service().equals(service) || !seen.add(port)) {
        problems.add(entry + ": variável que não é a de uma porta deste serviço");
        continue;
      }
      if (!matcher.group(2).equals(String.valueOf(port.defaultPort()))) {
        problems.add(entry + ": padrão diferente de " + port.defaultPort());
      }
      String container = matcher.group(3);
      String sameVariable = "${" + port.variable() + ":-" + port.defaultPort() + "}";
      if (port == Port.CRL ? !container.equals(sameVariable) : !container.matches("[0-9]+")) {
        problems.add(entry + ": porta do contêiner inesperada");
      }
    }
    for (Port port : Port.values()) {
      if (!seen.contains(port)) {
        problems.add(port.variable() + ": nenhuma porta publicada com a variável");
      }
    }
    return problems;
  }

  @Test
  void everyPublishedPortHasItsOwnVariableWithTodaysDefaultAndOnlyLoopback() throws Exception {
    assertThat(portProblems(services())).isEmpty();
  }

  @Test
  @SuppressWarnings("unchecked")
  void portCheckFindsFixedPortsChangedDefaultsAndAnotherBindAddress() throws Exception {
    Map<String, Object> real = services();
    String postgres = "${OKEI_PORT_POSTGRES:-" + Port.POSTGRES.defaultPort() + "}";
    String crl = "${OKEI_PORT_CRL:-" + Port.CRL.defaultPort() + "}";
    List<List<String>> baits =
        List.of(
            List.of("postgres", "127.0.0.1:" + Port.POSTGRES.defaultPort() + ":5432"),
            List.of("postgres", "127.0.0.1:${OKEI_PORT_POSTGRES:-25432}:5432"),
            List.of("postgres", "0.0.0.0:" + postgres + ":5432"),
            List.of("postgres", postgres + ":5432"),
            List.of("postgres", "${OKEI_BIND:-127.0.0.1}:" + postgres + ":5432"),
            List.of(
                "postgres",
                "127.0.0.1:${OKEI_PORT_KEYSTORE:-" + Port.KEYSTORE.defaultPort() + "}:5432"),
            List.of("okei-devtools", "127.0.0.1:" + crl + ":" + Port.CRL.defaultPort()));
    for (List<String> bait : baits) {
      Map<String, Object> services = new LinkedHashMap<>(real);
      Map<String, Object> service =
          new LinkedHashMap<>((Map<String, Object>) real.get(bait.get(0)));
      List<Object> ports = new ArrayList<>((List<?>) service.get("ports"));
      int index = bait.get(0).equals("okei-devtools") ? 1 : 0;
      ports.set(index, bait.get(1));
      service.put("ports", ports);
      services.put(bait.get(0), service);

      assertThat(portProblems(services)).as(bait.get(1)).isNotEmpty();
    }
  }

  @Test
  void crlHealthcheckReadsTheSameVariableAndNoServiceFixesItsContainerName() throws Exception {
    Map<String, Object> services = services();
    String healthcheck =
        String.valueOf(
            ((Map<?, ?>) ((Map<?, ?>) services.get("okei-devtools")).get("healthcheck")));
    String crl = "${" + Port.CRL.variable() + ":-" + Port.CRL.defaultPort() + "}";

    assertThat(healthcheck).contains("/dev/tcp/127.0.0.1/" + crl);
    assertThat(healthcheck.replace(crl, "")).doesNotContainPattern("/dev/tcp/[^ ]*/[0-9]");
    services.forEach((name, definition) ->
        assertThat(((Map<?, ?>) definition).containsKey("container_name")).as(name).isFalse());
  }

  @Test
  void localProfileReadsThePortsFileAndEveryPortFromItsVariable() throws Exception {
    Map<String, Object> profile = localProfile();
    java.util.function.Function<Port, String> variable =
        port -> "${" + port.variable() + ":" + port.defaultPort() + "}";

    assertThat(profile)
        .containsValues(
            "optional:file:.okei-local/ports.env[.properties]",
            "optional:file:../.okei-local/ports.env[.properties]");
    assertThat(String.valueOf(profile.get(".spring.datasource.url")))
        .contains("localhost:" + variable.apply(Port.POSTGRES) + "/");
    assertThat(String.valueOf(profile.get(".okei.keystore.datasource.url")))
        .contains("localhost:" + variable.apply(Port.KEYSTORE) + "/");
    assertThat(profile.get(".spring.mail.port")).isEqualTo(variable.apply(Port.SMTP));
    assertThat(profile.get(".okei.tsa.production.url"))
        .isEqualTo("http://localhost:" + variable.apply(Port.TSA) + "/tsa");
    assertThat(profile.get(".okei.tsa.sandbox.url"))
        .isEqualTo("http://localhost:" + variable.apply(Port.TSA) + "/tsa");
  }

  @Test
  void envExampleListsThePortVariablesAndTheProjectName() throws Exception {
    List<String> expected = new ArrayList<>(List.of(LocalPorts.PROJECT_VARIABLE));
    for (Port port : Port.values()) {
      expected.add(port.variable());
    }

    assertThat(envKeys(ROOT.resolve(".env.example"))).containsAll(expected);
  }

  // scripts/dev-ports.sh

  private static Path copyPortsScript(Path directory) throws IOException {
    Path scripts = Files.createDirectories(directory.resolve("scripts"));
    return Files.copy(ROOT.resolve("scripts/dev-ports.sh"), scripts.resolve("dev-ports.sh"));
  }

  @Test
  void portsScriptWritesOnlyTheProjectAndSevenFreePortsOwnerOnly() throws Exception {
    copyPortsScript(copy);
    Path file = copy.resolve(LocalPorts.FILE);

    assertThat(exec(copy, "bash", "scripts/dev-ports.sh", "Okei-Teste.A")).isZero();

    List<String> lines =
        Files.readAllLines(file).stream().filter(line -> !line.startsWith("#")).toList();
    assertThat(lines).hasSize(8).allMatch(line -> PORTS_FILE_LINE.matcher(line).matches());
    Map<String, String> values = LocalPorts.readFile(file);
    List<String> expectedKeys = new ArrayList<>(List.of(LocalPorts.PROJECT_VARIABLE));
    for (Port port : Port.values()) {
      expectedKeys.add(port.variable());
    }
    assertThat(values).containsOnlyKeys(expectedKeys);
    assertThat(values.get(LocalPorts.PROJECT_VARIABLE)).isEqualTo("okei-testea");
    LocalPorts ports = LocalPorts.resolve(name -> null, name -> null, values, copy);
    for (Port port : Port.values()) {
      assertThat(ports.port(port)).as(port.variable()).isBetween(20000, 29999);
      assertThat(ports.port(port)).isNotEqualTo(port.defaultPort());
    }
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        .isEqualTo("rw-------");
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file.getParent())))
        .isEqualTo("rwx------");
    assertThat(Files.readString(file)).doesNotContainPattern("(?i)password|secret|access|token");
    try (var leftovers = Files.list(file.getParent())) {
      assertThat(leftovers).containsExactly(file);
    }
  }

  @Test
  void portsScriptRefusesToOverwriteWithoutForceAndRefusesBadArguments() throws Exception {
    copyPortsScript(copy);
    Path file = copy.resolve(LocalPorts.FILE);
    assertThat(exec(copy, "bash", "scripts/dev-ports.sh", "okei-a")).isZero();
    String first = Files.readString(file);

    assertThat(exec(copy, "bash", "scripts/dev-ports.sh", "okei-b")).isEqualTo(1);
    assertThat(Files.readString(file)).isEqualTo(first);

    assertThat(exec(copy, "bash", "scripts/dev-ports.sh", "--force", "okei-b")).isZero();
    assertThat(LocalPorts.readFile(file)).containsEntry(LocalPorts.PROJECT_VARIABLE, "okei-b");

    assertThat(exec(copy, "bash", "scripts/dev-ports.sh", "--force", "--dir")).isEqualTo(2);
    assertThat(exec(copy, "bash", "scripts/dev-ports.sh", "--force", "a", "b")).isEqualTo(2);
    assertThat(exec(copy, "bash", "scripts/dev-ports.sh", "--force", "-_.")).isEqualTo(2);
    assertThat(LocalPorts.readFile(file)).containsEntry(LocalPorts.PROJECT_VARIABLE, "okei-b");
  }

  @Test
  void portsScriptWithoutANameUsesTheNormalizedDirectoryName() throws Exception {
    Path repository = Files.createDirectories(copy.resolve("Okei Clone_B"));
    copyPortsScript(repository);

    assertThat(exec(repository, "bash", "scripts/dev-ports.sh")).isZero();

    assertThat(LocalPorts.readFile(repository.resolve(LocalPorts.FILE)))
        .containsEntry(LocalPorts.PROJECT_VARIABLE, "okeiclone_b");
  }

  @Test
  void portsScriptToleratesAContainerRemovedDuringTheDockerQuery() throws Exception {
    copyPortsScript(copy);
    Path bin = Files.createDirectories(copy.resolve("bin"));
    Path docker =
        Files.writeString(
            bin.resolve("docker"),
            "#!/bin/sh\ncase \"$1\" in ps) echo removido ;; inspect) exit 1 ;; esac\n");
    Files.setPosixFilePermissions(docker, PosixFilePermissions.fromString("rwx------"));
    ProcessBuilder builder =
        new ProcessBuilder("bash", "scripts/dev-ports.sh", "okei-corrida")
            .directory(copy.toFile())
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD);
    builder.environment().put("PATH", bin + ":" + System.getenv("PATH"));
    Process process = builder.start();
    assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();

    assertThat(process.exitValue()).isZero();
    assertThat(LocalPorts.readFile(copy.resolve(LocalPorts.FILE)))
        .containsEntry(LocalPorts.PROJECT_VARIABLE, "okei-corrida");
  }

  @Test
  void portsScriptSkipsABlockWithAPortInUse() throws Exception {
    copyPortsScript(copy);
    Path file = copy.resolve(LocalPorts.FILE);
    assertThat(exec(copy, "bash", "scripts/dev-ports.sh", "okei-ocupado")).isZero();
    int first = Integer.parseInt(LocalPorts.readFile(file).get(Port.S3.variable()));

    try (java.net.ServerSocket busy =
        new java.net.ServerSocket(first, 1, java.net.InetAddress.getLoopbackAddress())) {
      assertThat(exec(copy, "bash", "scripts/dev-ports.sh", "--force", "okei-ocupado")).isZero();
    }

    Map<String, String> values = LocalPorts.readFile(file);
    for (Port port : Port.values()) {
      assertThat(Integer.parseInt(values.get(port.variable()))).isNotEqualTo(first);
    }
  }

  // Números de porta do ambiente local fora da fonte única

  private static final Path LOCAL_PORTS_SOURCE =
      Path.of("src/test/java/io/github/okeimind/testing/LocalPorts.java");

  private static final Path LOCAL_PROFILE = Path.of("src/main/resources/application-local.yml");

  /**
   * Ocorrências dos sete números padrão nos fontes do módulo, como {@code arquivo:linha número}.
   * Ficam de fora o {@link LocalPorts} e, no {@code application-local.yml}, só o padrão da própria
   * variável ({@code ${OKEI_PORT_<NOME>:<padrão>}}).
   */
  private static List<String> fixedPortNumbersIn(Path module) throws IOException {
    StringBuilder alternatives = new StringBuilder();
    for (Port port : Port.values()) {
      alternatives.append(alternatives.isEmpty() ? "" : "|").append(port.defaultPort());
    }
    Pattern number = Pattern.compile("(?<![0-9])(" + alternatives + ")(?![0-9])");
    List<String> found = new ArrayList<>();
    try (var files = Files.walk(module.resolve("src"))) {
      for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
        Path relative = module.relativize(file);
        if (relative.equals(LOCAL_PORTS_SOURCE)) {
          continue;
        }
        List<String> lines = Files.readAllLines(file, StandardCharsets.ISO_8859_1);
        for (int i = 0; i < lines.size(); i++) {
          String line = lines.get(i);
          if (relative.equals(LOCAL_PROFILE)) {
            for (Port port : Port.values()) {
              line = line.replace("${" + port.variable() + ":" + port.defaultPort() + "}", "");
            }
          }
          Matcher matcher = number.matcher(line);
          while (matcher.find()) {
            found.add(relative + ":" + (i + 1) + " " + matcher.group(1));
          }
        }
      }
    }
    return found;
  }

  @Test
  void noLocalPortNumberIsWrittenOutsideTheLocalPortsType() throws Exception {
    assertThat(fixedPortNumbersIn(ROOT.resolve("okei-platform"))).isEmpty();
  }

  @Test
  void portNumberScanFindsTheBaitInCodeYamlAndSql() throws Exception {
    Path module = copy.resolve("module");
    Path tests =
        Files.createDirectories(module.resolve("src/test/java/io/github/okeimind/testing"));
    Path resources = Files.createDirectories(module.resolve("src/main/resources/db/local"));
    int s3 = Port.S3.defaultPort();
    int tsa = Port.TSA.defaultPort();
    Files.writeString(tests.resolve("LocalPorts.java"), "int s3 = " + s3 + ";\n");
    Files.writeString(
        tests.resolve("SomeIT.java"), "URI.create(\"http://localhost:" + tsa + "\");\n");
    Files.writeString(
        tests.resolve("OtherTest.java"), "int port = 2" + s3 + "; int id = " + s3 + "1;\n");
    Files.writeString(
        resources.getParent().getParent().resolve("application-local.yml"),
        "url: http://localhost:${OKEI_PORT_TSA:"
            + tsa
            + "}/tsa\n"
            + "smtp: ${OKEI_PORT_SMTP:"
            + tsa
            + "}\n"
            + "port: "
            + Port.SMTP.defaultPort()
            + "\n");
    Files.writeString(resources.resolve("afterMigrate.sql"), "'http://localhost:" + s3 + "'\n");

    assertThat(fixedPortNumbersIn(module))
        .containsExactlyInAnyOrder(
            "src/main/resources/application-local.yml:2 " + tsa,
            "src/main/resources/application-local.yml:3 " + Port.SMTP.defaultPort(),
            "src/main/resources/db/local/afterMigrate.sql:1 " + s3,
            "src/test/java/io/github/okeimind/testing/SomeIT.java:1 " + tsa);
  }
}
