package io.github.okeimind;

import static io.github.okeimind.LocalEnvironmentFilesTest.ROOT;
import static io.github.okeimind.LocalEnvironmentFilesTest.envValues;
import static io.github.okeimind.LocalEnvironmentFilesTest.exec;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.HookTestRepository.Result;
import io.github.okeimind.shared.LocalCredentialsCheck;
import io.github.okeimind.shared.MissingLocalCredentialsException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.bootstrap.DefaultBootstrapContext;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;

/**
 * Credenciais do perfil {@code local} por papel: o {@code scripts/dev-credentials.sh} roda numa
 * cópia, e a configuração da aplicação é carregada pelo Spring com o {@code .okei-local/} da cópia.
 * O teste confere o que cada papel recebe, contra a lista fixa abaixo, e com que usuário do banco
 * ele conecta.
 */
class LocalEnvironmentCredentialsTest {

  /** Credenciais de cada papel, a mesma lista do guia. */
  private static final Map<String, Set<String>> CREDENTIALS =
      Map.of(
          "api",
          Set.of(
              "OKEI_DB_ADMIN_PASSWORD",
              "OKEI_DB_API_PASSWORD",
              "OKEI_KEYSTORE_DB_ADMIN_PASSWORD",
              "OKEI_KEYSTORE_DB_APP_PASSWORD",
              "OKEI_S3_ACCESS_KEY",
              "OKEI_S3_SECRET_KEY"),
          "worker",
          Set.of(
              "OKEI_DB_ADMIN_PASSWORD",
              "OKEI_DB_WORKER_PASSWORD",
              "OKEI_KEYSTORE_DB_ADMIN_PASSWORD",
              "OKEI_KEYSTORE_DB_APP_PASSWORD",
              "OKEI_KEYSTORE_DB_MAINTAINER_PASSWORD",
              "OKEI_S3_ACCESS_KEY",
              "OKEI_S3_SECRET_KEY"),
          "seal",
          Set.of(
              "OKEI_DB_ADMIN_PASSWORD",
              "OKEI_DB_SEAL_PASSWORD",
              "OKEI_KEYSTORE_DB_ADMIN_PASSWORD",
              "OKEI_KEYSTORE_DB_APP_PASSWORD",
              "OKEI_S3_ACCESS_KEY",
              "OKEI_S3_SECRET_KEY"),
          "validator",
          Set.of("OKEI_DB_ADMIN_PASSWORD", "OKEI_DB_VALIDATOR_PASSWORD"),
          "ops",
          Set.of("OKEI_DB_OPS_PASSWORD"));

  /** Senha de runtime de cada papel do banco principal e o único papel que a recebe. */
  private static final Map<String, String> DATABASE_PASSWORDS =
      Map.of(
          "OKEI_DB_API_PASSWORD", "api",
          "OKEI_DB_WORKER_PASSWORD", "worker",
          "OKEI_DB_SEAL_PASSWORD", "seal",
          "OKEI_DB_VALIDATOR_PASSWORD", "validator",
          "OKEI_DB_OPS_PASSWORD", "ops");

  private static final Pattern REFERENCE = Pattern.compile("\\$\\{(OKEI_[A-Z0-9_]+)");

  @TempDir Path copy;

  private Path local;

  @BeforeEach
  void generate() throws Exception {
    Path scripts = Files.createDirectories(copy.resolve("scripts"));
    Files.copy(ROOT.resolve("scripts/dev-credentials.sh"), scripts.resolve("dev-credentials.sh"));
    local = copy.resolve(".okei-local");
    run();
  }

  private void run(String... arguments) throws Exception {
    List<String> command = new ArrayList<>(List.of("bash", "scripts/dev-credentials.sh"));
    command.addAll(List.of(arguments));
    assertThat(exec(copy, command.toArray(String[]::new))).isZero();
  }

  private Path roleFile(String role) {
    return local.resolve("roles").resolve(role + ".env");
  }

  private static Set<String> roles() {
    return new TreeSet<>(CREDENTIALS.keySet());
  }

  /**
   * Configuração que a aplicação carrega com os perfis dados, sem as variáveis de ambiente da
   * máquina e com o {@code .okei-local/} da cópia no lugar do da raiz do repositório.
   */
  private StandardEnvironment load(String... profiles) {
    StandardEnvironment environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
    environment
        .getPropertySources()
        .remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
    DefaultResourceLoader loader =
        new DefaultResourceLoader() {
          @Override
          public Resource getResource(String location) {
            if (location.startsWith("file:.okei-local/")) {
              return new FileSystemResource(copy.resolve(location.substring("file:".length())));
            }
            if (location.startsWith("file:../.okei-local/")) {
              return new FileSystemResource(copy.resolve("missing").resolve(location.substring(8)));
            }
            return super.getResource(location);
          }
        };
    ConfigDataEnvironmentPostProcessor.applyTo(
        environment, loader, new DefaultBootstrapContext(), profiles);
    assertThat(environment.getActiveProfiles()).containsExactly(profiles);
    return environment;
  }

  private static Set<String> propertyNames(StandardEnvironment environment) {
    Set<String> names = new TreeSet<>();
    for (PropertySource<?> source : environment.getPropertySources()) {
      if (source instanceof EnumerablePropertySource<?> properties) {
        names.addAll(Arrays.asList(properties.getPropertyNames()));
      }
    }
    return names;
  }

  /** Credenciais que o processo com esta configuração consegue ler, com o valor. */
  private static Map<String, String> credentials(StandardEnvironment environment) {
    Map<String, String> found = new TreeMap<>();
    for (String name : propertyNames(environment)) {
      if (name.startsWith("OKEI_") && !name.startsWith("OKEI_PORT_")) {
        found.put(name, environment.getRequiredProperty(name));
      }
    }
    return found;
  }

  /** Credenciais citadas nas propriedades da configuração. */
  private static Set<String> referenced(StandardEnvironment environment) {
    Set<String> names = new TreeSet<>();
    for (PropertySource<?> source : environment.getPropertySources()) {
      if (source instanceof EnumerablePropertySource<?> properties) {
        for (String name : properties.getPropertyNames()) {
          Matcher matcher = REFERENCE.matcher(String.valueOf(properties.getProperty(name)));
          while (matcher.find()) {
            if (!matcher.group(1).startsWith("OKEI_PORT_")) {
              names.add(matcher.group(1));
            }
          }
        }
      }
    }
    return names;
  }

  @ParameterizedTest
  @MethodSource("roles")
  void eachRoleReadsExactlyTheCredentialsItUses(String role) throws Exception {
    Map<String, String> all = envValues(local.resolve("compose.env"));

    StandardEnvironment environment = load("local", role);

    Map<String, String> read = credentials(environment);
    assertThat(read.keySet()).isEqualTo(CREDENTIALS.get(role));
    assertThat(all).containsAllEntriesOf(read);
    assertThat(envValues(roleFile(role))).isEqualTo(read);
    assertThat(referenced(environment)).as("usadas").isEqualTo(CREDENTIALS.get(role));
    assertThat(propertyNames(environment))
        .as("toda propriedade do papel tem valor")
        .allSatisfy(name -> assertThat(environment.getProperty(name)).isNotNull());
  }

  @Test
  void eachDatabasePasswordReachesOnlyItsOwnRole() {
    Map<String, Set<String>> receivers = new TreeMap<>();
    for (String role : roles()) {
      for (String name : credentials(load("local", role)).keySet()) {
        receivers.computeIfAbsent(name, key -> new TreeSet<>()).add(role);
      }
    }

    DATABASE_PASSWORDS.forEach(
        (name, role) -> assertThat(receivers.get(name)).as(name).containsExactly(role));
    assertThat(receivers.get("OKEI_KEYSTORE_DB_MAINTAINER_PASSWORD")).containsExactly("worker");
    assertThat(receivers).doesNotContainKey("OKEI_KEYSTORE_DB_MIGRATOR_PASSWORD");
  }

  /** Nas duas ordens dos perfis: vence o usuário do papel, e não o último arquivo lido. */
  @ParameterizedTest
  @MethodSource("roles")
  void eachRoleConnectsWithItsOwnDatabaseUser(String role) throws Exception {
    String password =
        envValues(local.resolve("compose.env")).get("OKEI_DB_" + role.toUpperCase() + "_PASSWORD");

    for (String[] profiles : new String[][] {{"local", role}, {role, "local"}}) {
      StandardEnvironment environment = load(profiles);

      assertThat(environment.getProperty("spring.datasource.username")).isEqualTo("app_" + role);
      assertThat(environment.getProperty("spring.datasource.password")).isEqualTo(password);
    }
  }

  @Test
  void localProfileWithoutARoleReadsTheApiCredentials() throws Exception {
    StandardEnvironment environment = load("local");

    assertThat(credentials(environment)).isEqualTo(envValues(roleFile("api")));
    assertThat(credentials(environment).keySet()).isEqualTo(CREDENTIALS.get("api"));
    assertThat(environment.getProperty("spring.datasource.username")).isEqualTo("app_api");
  }

  @Test
  void roleFilesAreOneForEachRoleAndOnlyTheOwnerReadsThem() throws Exception {
    Path directory = local.resolve("roles");
    try (var files = Files.list(directory)) {
      assertThat(files.map(file -> file.getFileName().toString()))
          .containsExactlyInAnyOrder(
              "api.env", "worker.env", "seal.env", "validator.env", "ops.env");
    }
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(directory)))
        .isEqualTo("rwx------");
    for (String role : roles()) {
      assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(roleFile(role))))
          .as(role)
          .isEqualTo("rw-------");
      if (Files.exists(ROOT.resolve(".git"))) {
        assertThat(exec(ROOT, "git", "check-ignore", "-q", ".okei-local/roles/" + role + ".env"))
            .as(role)
            .isZero();
      }
    }
  }

  @Test
  void roleFilesAreRebuiltFromTheExistingCredentialsWithTheSameValues() throws Exception {
    Map<String, Map<String, String>> before = roleValues();
    Files.delete(roleFile("worker"));
    Files.writeString(roleFile("ops"), "OKEI_DB_API_PASSWORD=stale\n");

    run();

    assertThat(roleValues()).isEqualTo(before);
  }

  @Test
  void aVariableMissingFromTheExistingCredentialsReachesItsRoleAndTheOthersDoNotChange()
      throws Exception {
    Map<String, Map<String, String>> before = roleValues();
    Path credentials = local.resolve("compose.env");
    Files.write(
        credentials,
        Files.readAllLines(credentials).stream()
            .filter(line -> !line.startsWith("OKEI_DB_OPS_PASSWORD="))
            .toList());

    run();

    Map<String, Map<String, String>> after = roleValues();
    assertThat(after.remove("ops").get("OKEI_DB_OPS_PASSWORD"))
        .matches("[A-Za-z0-9]{32}")
        .isNotEqualTo(before.remove("ops").get("OKEI_DB_OPS_PASSWORD"));
    assertThat(after).isEqualTo(before);
  }

  @Test
  void roleFilesFollowTheNewCredentialsWithForce() throws Exception {
    Map<String, Map<String, String>> before = roleValues();

    run("--force");

    Map<String, String> all = envValues(local.resolve("compose.env"));
    roleValues()
        .forEach((role, values) -> {
          assertThat(all).as(role).containsAllEntriesOf(values);
          assertThat(values.keySet()).as(role).isEqualTo(CREDENTIALS.get(role));
          values.forEach((name, value) ->
              assertThat(value).as(role + " " + name).isNotEqualTo(before.get(role).get(name)));
        });
  }

  private Map<String, Map<String, String>> roleValues() throws Exception {
    Map<String, Map<String, String>> values = new TreeMap<>();
    for (String role : roles()) {
      values.put(role, envValues(roleFile(role)));
    }
    return values;
  }

  @Test
  void existingCredentialsAndMasterKeyGoBackToTheOwnerOnly() throws Exception {
    List<Path> files = List.of(local.resolve("compose.env"), local.resolve("kms/master.key"));
    for (Path file : files) {
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
    }

    run();

    for (Path file : files) {
      assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
          .as(file.getFileName().toString())
          .isEqualTo("rw-------");
    }
  }

  /** Sem a quebra no fim do arquivo, a variável acrescentada não pode colar na última linha. */
  @Test
  void aMissingVariableIsAddedToAFileWithoutTheLastLineBreak() throws Exception {
    Path credentials = local.resolve("compose.env");
    Map<String, String> before = envValues(credentials);
    String lines =
        String.join(
            "\n",
            Files.readAllLines(credentials).stream()
                .filter(line -> !line.startsWith("OKEI_DB_OPS_PASSWORD="))
                .toList());
    assertThat(lines).endsWith("OKEI_S3_SECRET_KEY=" + before.get("OKEI_S3_SECRET_KEY"));
    Files.writeString(credentials, lines);

    run();

    Map<String, String> after = envValues(credentials);
    assertThat(after.remove("OKEI_DB_OPS_PASSWORD")).matches("[A-Za-z0-9]{32}");
    before.remove("OKEI_DB_OPS_PASSWORD");
    assertThat(after).isEqualTo(before);
  }

  // Credencial que falta na subida

  /** A conferência da subida, com {@code okei.environment} e as propriedades dadas. */
  private static void check(StandardEnvironment environment, String name, String... properties) {
    Map<String, Object> values = new TreeMap<>(Map.of("okei.environment", name));
    for (String property : properties) {
      values.put(property, "from-the-environment");
    }
    environment.getPropertySources().addFirst(new MapPropertySource("test", values));
    new LocalCredentialsCheck().postProcessEnvironment(environment, new SpringApplication());
  }

  @ParameterizedTest
  @MethodSource("roles")
  void aRoleWithoutItsFileIsRefusedAndTheMessageNamesTheFileTheVariablesAndTheScript(String role)
      throws Exception {
    Files.delete(roleFile(role));
    StandardEnvironment environment = load("local", role);

    assertThatThrownBy(() -> check(environment, "local"))
        .isInstanceOf(MissingLocalCredentialsException.class)
        .hasMessageContaining(".okei-local/roles/" + role + ".env")
        .hasMessageContaining("scripts/dev-credentials.sh")
        .satisfies(error -> assertThat(variables(error)).isEqualTo(CREDENTIALS.get(role)));
  }

  @Test
  void theLocalProfileWithoutARoleAsksForTheApiFile() throws Exception {
    Files.delete(roleFile("api"));
    StandardEnvironment environment = load("local");

    assertThatThrownBy(() -> check(environment, "local"))
        .hasMessageContaining(".okei-local/roles/api.env");
  }

  @Test
  void aVariableMissingFromTheRoleFileIsTheOnlyOneNamed() throws Exception {
    List<String> lines = Files.readAllLines(roleFile("worker"));
    Files.write(
        roleFile("worker"),
        lines.stream().filter(line -> !line.startsWith("OKEI_S3_SECRET_KEY=")).toList());
    StandardEnvironment environment = load("local", "worker");

    assertThatThrownBy(() -> check(environment, "local"))
        .satisfies(error -> assertThat(variables(error)).containsExactly("OKEI_S3_SECRET_KEY"));
  }

  @ParameterizedTest
  @MethodSource("roles")
  void aRoleWithItsFileOrWithTheVariablesInTheEnvironmentIsAccepted(String role) throws Exception {
    StandardEnvironment withFile = load("local", role);
    assertThatCode(() -> check(withFile, "local")).doesNotThrowAnyException();

    Files.delete(roleFile(role));
    StandardEnvironment withVariables = load("local", role);
    assertThatCode(
            () -> check(withVariables, "local", CREDENTIALS.get(role).toArray(String[]::new)))
        .doesNotThrowAnyException();
  }

  private static Set<String> variables(Throwable error) {
    Set<String> names = new TreeSet<>();
    Matcher matcher = Pattern.compile("OKEI_[A-Z0-9_]+").matcher(error.getMessage());
    while (matcher.find()) {
      names.add(matcher.group());
    }
    return names;
  }

  /** O processo real, num diretório sem {@code .okei-local/}: o que quem o roda lê na saída. */
  @ParameterizedTest
  @CsvSource({
    "io.github.okeimind.OkeiApplication, validator",
    "io.github.okeimind.OkeiApplication, api",
    "io.github.okeimind.ops.cli.OpsTool, ops"
  })
  void theProcessWithoutTheRoleFileSaysWhatToRun(String main, String role) throws Exception {
    Path empty = Files.createDirectories(copy.resolve("vazio/modulo"));
    List<String> command =
        new ArrayList<>(
            List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                main));
    if (role.equals("ops")) {
      command.addAll(List.of("register-operator", "--bootstrap", "--name", "Teste"));
    }
    ProcessBuilder builder = new ProcessBuilder(command).directory(empty.toFile());
    builder.environment().keySet().removeIf(name -> name.startsWith("OKEI_"));
    builder.environment().put("OKEI_ENVIRONMENT", "local");
    builder
        .environment()
        .put("SPRING_PROFILES_ACTIVE", role.equals("ops") ? "local" : "local," + role);

    // Sobe a aplicação de verdade, que numa máquina cheia demora mais que um script
    Result start = CappedCommand.run(builder, Duration.ofSeconds(120));

    assertThat(start.exitCode()).isNotZero();
    assertThat(start.output())
        .contains(
            // A ferramenta de operação repete o motivo na linha de erro dela, fora do log
            (role.equals("ops") ? "erro: startup_failed (" : "")
                + "Refusing to start: the local profile has no value for ")
        .contains(".okei-local/roles/" + role + ".env")
        .contains("scripts/dev-credentials.sh");
  }

  // Guia e README

  private static String section(String document, String title) throws Exception {
    String text = Files.readString(ROOT.resolve(document), StandardCharsets.UTF_8);
    int start = text.indexOf("\n## " + title + "\n");
    assertThat(start).as(document + ": " + title).isNotNegative();
    int end = text.indexOf("\n## ", start + 1);
    return end < 0 ? text.substring(start) : text.substring(start, end);
  }

  private static List<String> paragraphs(String text) {
    return List.of(text.split("\n\n"));
  }

  /** A tabela do guia: papel, usuário do banco e as credenciais, iguais à lista deste teste. */
  @ParameterizedTest
  @MethodSource("roles")
  void guideListsTheCredentialsOfEachRole(String role) throws Exception {
    List<String> rows =
        section("docs/dev/ambiente-local.md", "Credenciais")
            .lines()
            .filter(line -> line.startsWith("| `" + role + "` |"))
            .toList();

    assertThat(rows).hasSize(1);
    assertThat(rows.getFirst()).contains("| `app_" + role + "` |");
    Set<String> listed = new TreeSet<>();
    Matcher matcher = Pattern.compile("`(OKEI_[A-Z0-9_]+)`").matcher(rows.getFirst());
    while (matcher.find()) {
      listed.add(matcher.group(1));
    }
    assertThat(listed).isEqualTo(CREDENTIALS.get(role));
  }

  @ParameterizedTest
  @CsvSource({"docs/dev/ambiente-local.md, Credenciais", "README.md, Ambiente local"})
  void documentsSayWhoReadsTheOpsPasswordAndTheMigrationCredentials(String document, String title)
      throws Exception {
    List<String> paragraphs = paragraphs(section(document, title));

    assertThat(paragraphs)
        .as("cada papel")
        .anySatisfy(paragraph ->
            assertThat(paragraph).contains("`api`", "`worker`", "`seal`", "`validator`", "`ops`"))
        .as("app_ops")
        .anySatisfy(paragraph ->
            assertThat(paragraph)
                .contains("`OKEI_DB_OPS_PASSWORD`")
                .containsIgnoringCase("só")
                .contains("`ops`"))
        .as("administração")
        .anySatisfy(paragraph ->
            assertThat(paragraph)
                .contains("`okei_admin`", "`okei_keystore_admin`")
                .containsAnyOf("migração", "migrações")
                .contains("Fora do modo local"));
  }
}
