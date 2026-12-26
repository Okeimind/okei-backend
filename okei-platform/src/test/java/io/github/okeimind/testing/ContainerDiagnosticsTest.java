package io.github.okeimind.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Prazo único de subida dos contêineres e diagnóstico da falha de subida. */
class ContainerDiagnosticsTest {

  private static final SecureRandom RANDOM = new SecureRandom();

  private static String randomHex(int bytes) {
    byte[] value = new byte[bytes];
    RANDOM.nextBytes(value);
    return HexFormat.of().formatHex(value);
  }

  @Test
  void defaultTimeoutIsFiveMinutes() {
    assertThat(ContainerStartup.DEFAULT_TIMEOUT).isEqualTo(Duration.ofMinutes(5));
    assertThat(ContainerStartup.timeout(null, null)).isEqualTo(Duration.ofMinutes(5));
    assertThat(ContainerStartup.timeout(" ", "")).isEqualTo(Duration.ofMinutes(5));
  }

  @Test
  void timeoutIsReadFromThePropertyOrTheEnvironment() {
    assertThat(ContainerStartup.timeout("PT2M", null)).isEqualTo(Duration.ofMinutes(2));
    assertThat(ContainerStartup.timeout("90", null)).isEqualTo(Duration.ofSeconds(90));
    assertThat(ContainerStartup.timeout(null, "PT7M")).isEqualTo(Duration.ofMinutes(7));
    assertThat(ContainerStartup.timeout("", "600")).isEqualTo(Duration.ofMinutes(10));
    assertThat(ContainerStartup.timeout("PT3M", "PT7M")).isEqualTo(Duration.ofMinutes(3));
  }

  @ParameterizedTest
  @ValueSource(strings = {"0", "PT0S", "-5", "PT-1M", "five minutes", "99999999999999999999"})
  void invalidTimeoutIsRefusedWithTheNameOfThePropertyAndWithoutTheValue(String invalid) {
    String fixedMessage =
        ContainerStartup.PROPERTY
            + " (or the environment variable "
            + ContainerStartup.ENVIRONMENT
            + ") must be a positive duration in ISO-8601, such as PT5M, or in seconds";
    String marked = invalid + " " + randomHex(8);

    for (String[] source :
        List.of(
            new String[] {invalid, null},
            new String[] {null, invalid},
            new String[] {marked, "PT1M"},
            new String[] {null, marked})) {
      assertThatThrownBy(() -> ContainerStartup.timeout(source[0], source[1]))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage(fixedMessage)
          .hasNoCause();
    }
  }

  @Test
  void diagnosticHasStateWaitRunningContainersAndTheLog() {
    String logs = sampleLog(10, "", "");

    String diagnostic =
        ContainerDiagnostics.describe(
            "chrislusf/seaweedfs:4.57",
            "status=running, running=true, exit code=0",
            Duration.ofMinutes(5),
            Duration.ofSeconds(301),
            17,
            Map.of("PATH", "/usr/bin"),
            logs);

    assertThat(diagnostic)
        .contains("chrislusf/seaweedfs:4.57")
        .contains("PT5M")
        .contains("PT5M1S")
        .contains(ContainerStartup.PROPERTY)
        .contains("status=running, running=true, exit code=0")
        .contains("Running containers on the Docker daemon: 17.")
        .endsWith(logs.strip());
  }

  @Test
  void canaryCredentialsNeverReachTheDiagnostic() {
    String accessKey = "test" + randomHex(8);
    String secretKey = randomHex(24);
    Map<String, String> environment =
        Map.of(
            "AWS_ACCESS_KEY_ID", accessKey,
            "AWS_SECRET_ACCESS_KEY", secretKey,
            "PATH", "/usr/bin");
    String logs = sampleLog(20, accessKey, secretKey);

    String diagnostic = describe(environment, logs);

    assertThat(logs).contains(accessKey).contains(secretKey);
    assertThat(diagnostic)
        .doesNotContain(accessKey)
        .doesNotContain(secretKey)
        .contains(ContainerDiagnostics.REDACTED);
  }

  @Test
  void credentialsInNameValuePairsAreRedactedEvenWithoutTheEnvironment() {
    String password = randomHex(12);
    String token = randomHex(16);
    String logs =
        """
        starting with POSTGRES_PASSWORD=%s
        config: {"auth_token": "%s"}
        """
            .formatted(password, token);

    String diagnostic = describe(Map.of(), logs);

    assertThat(diagnostic)
        .doesNotContain(password)
        .doesNotContain(token)
        .contains("POSTGRES_PASSWORD=" + ContainerDiagnostics.REDACTED);
  }

  /** Nome de variável sensível gerado a cada execução, com o termo dado no fim. */
  private static String sensitiveName(String term) {
    return "CANARY_" + randomLetters(6).toUpperCase(Locale.ROOT) + "_" + term;
  }

  private static String randomLetters(int count) {
    StringBuilder letters = new StringBuilder(count);
    for (int i = 0; i < count; i++) {
      char base = RANDOM.nextBoolean() ? 'a' : 'A';
      letters.append((char) (base + RANDOM.nextInt(26)));
    }
    return letters.toString();
  }

  /** Segredo falso com maiúsculas, minúsculas, dígitos, aspas e barra invertida. */
  private static String canarySecret() {
    return randomLetters(8)
        + randomHex(4)
        + "\""
        + randomLetters(3)
        + "\\"
        + randomLetters(3)
        + "'";
  }

  private static String escaped(String value, String characters) {
    StringBuilder escaped = new StringBuilder();
    for (char c : value.toCharArray()) {
      if (characters.indexOf(c) >= 0) {
        escaped.append('\\');
      }
      escaped.append(c);
    }
    return escaped.toString();
  }

  /**
   * O valor de uma variável sensível do contêiner sai trocado também em outra forma: maiúsculas,
   * minúsculas, Base64 (padrão e URL, com e sem preenchimento), hexadecimal (minúsculo e
   * maiúsculo), com barra invertida antes das aspas e da própria barra, e codificado em URL. O
   * texto em volta de cada forma fica como está.
   */
  @Test
  void transformedFormsOfAContainerSecretAreRedacted() {
    String name = sensitiveName("SECRET");
    String secret = canarySecret();
    byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
    Map<String, String> forms = new LinkedHashMap<>();
    forms.put("upper", secret.toUpperCase(Locale.ROOT));
    forms.put("lower", secret.toLowerCase(Locale.ROOT));
    forms.put("base64", Base64.getEncoder().encodeToString(bytes));
    forms.put("base64-unpadded", Base64.getEncoder().withoutPadding().encodeToString(bytes));
    forms.put("base64url", Base64.getUrlEncoder().encodeToString(bytes));
    forms.put("base64url-unpadded", Base64.getUrlEncoder().withoutPadding().encodeToString(bytes));
    forms.put("hex", HexFormat.of().formatHex(bytes));
    forms.put("hex-upper", HexFormat.of().withUpperCase().formatHex(bytes));
    forms.put("json-escaped", escaped(secret, "\\\""));
    forms.put("quotes-escaped", escaped(secret, "\"'"));
    forms.put("all-escaped", escaped(secret, "\\\"'"));
    forms.put("url-encoded", URLEncoder.encode(secret, StandardCharsets.UTF_8));
    StringBuilder logs = new StringBuilder();
    forms.forEach((form, value) ->
        logs.append("dump ").append(form).append(" <").append(value).append("> end\n"));

    String redacted = ContainerDiagnostics.redact(logs.toString(), Map.of(name, secret));

    forms.forEach((form, value) -> {
      assertThat(redacted).as(form).doesNotContain(value);
      assertThat(redacted).as(form).contains("dump " + form + " <[redacted]> end\n");
    });
  }

  /**
   * Limite descrito no guia: o Base64 de um texto maior que contém o valor (como {@code
   * usuario:valor} codificado junto) não é reconhecido, porque o alinhamento muda os caracteres.
   */
  @Test
  void base64OfALargerTextWithTheValueIsNotRecognized() {
    String name = sensitiveName("PASSWORD");
    String secret = randomHex(12);
    String basic =
        Base64.getEncoder().encodeToString(("user:" + secret).getBytes(StandardCharsets.UTF_8));

    assertThat(ContainerDiagnostics.redact("auth " + basic, Map.of(name, secret)))
        .isEqualTo("auth " + basic);
  }

  /** Par {@code NOME valor} com um ou mais espaços ou tabulação, sem {@code =} nem {@code :}. */
  @Test
  void spaceSeparatedPairsAreRedactedWithoutTheEnvironment() {
    String password = randomHex(12);
    String token = randomHex(16);
    String secret = randomHex(10);
    String logs =
        """
        starting with %s %s
        using %s   %s now
        key %s\t%s
        """
            .formatted(
                sensitiveName("PASSWORD"),
                password,
                sensitiveName("TOKEN"),
                token,
                sensitiveName("ACCESS_KEY"),
                secret);

    String redacted = ContainerDiagnostics.redact(logs, Map.of());

    assertThat(redacted)
        .doesNotContain(password)
        .doesNotContain(token)
        .doesNotContain(secret)
        .contains(" [redacted]\nusing ")
        .contains("   [redacted] now\n")
        .contains("\t[redacted]\n");
  }

  /** Par em JSON, com espaço ou sem, e com aspas escapadas dentro do valor. */
  @Test
  void jsonPairsAreRedactedWithoutTheEnvironment() {
    String password = randomHex(12);
    String token = randomHex(16);
    String quoted = randomHex(6) + "\\\"" + randomHex(6);
    String logs =
        """
        config: {"%s": "%s", "level": "info"}
        config: {"%s":"%s"}
        config: {"%s" :  "%s"}
        """
            .formatted(
                sensitiveName("PASSWORD").toLowerCase(Locale.ROOT),
                password,
                sensitiveName("TOKEN"),
                token,
                sensitiveName("SECRET"),
                quoted);

    String redacted = ContainerDiagnostics.redact(logs, Map.of());

    assertThat(redacted)
        .doesNotContain(password)
        .doesNotContain(token)
        .doesNotContain(quoted.substring(quoted.length() - 6))
        .contains("\": [redacted], \"level\": \"info\"}")
        .contains("\":[redacted]}");
  }

  /** Par de linha de comando: opção longa com o nome da variável ou com o termo, e {@code -p}. */
  @Test
  void commandLinePairsAreRedactedWithoutTheEnvironment() {
    String name = sensitiveName("PASSWORD");
    String[] values = {randomHex(8), randomHex(8), randomHex(8), randomHex(8), randomHex(8)};
    String logs =
        """
        exec server --%s %s --port 8080
        exec server --%s=%s
        exec client --senha %s
        exec client --password '%s'
        exec client -p %s -h db
        """
            .formatted(name, values[0], name, values[1], values[2], values[3], values[4]);

    String redacted = ContainerDiagnostics.redact(logs, Map.of());

    for (String value : values) {
      assertThat(redacted).doesNotContain(value);
    }
    assertThat(redacted)
        .contains("--" + name + " [redacted] --port 8080")
        .contains("--senha [redacted]\n")
        .contains("-p [redacted] -h db");
  }

  /**
   * Valor sensível com menos de {@value ContainerDiagnostics#MIN_LITERAL_LENGTH} caracteres não é
   * trocado no texto inteiro, para não embaralhar o log; no par com o nome ele continua trocado.
   * Com {@value ContainerDiagnostics#MIN_LITERAL_LENGTH} caracteres a troca vale no texto todo.
   */
  @Test
  void valueShorterThanTheLimitIsReplacedOnlyInItsPair() {
    assertThat(ContainerDiagnostics.MIN_LITERAL_LENGTH).isEqualTo(6);
    String shortName = sensitiveName("PASSWORD");
    String shortValue = randomLetters(5);
    String longName = sensitiveName("TOKEN");
    String longValue = randomLetters(6);
    String logs =
        """
        loaded %s items and %s rows
        %s=%s
        """
            .formatted(shortValue, longValue, shortName, shortValue);

    String redacted =
        ContainerDiagnostics.redact(logs, Map.of(shortName, shortValue, longName, longValue));

    assertThat(redacted)
        .startsWith("loaded " + shortValue + " items and [redacted] rows\n")
        .contains(shortName + "=[redacted]");
  }

  @Test
  void logWithoutCanaryComesOutWholeEvenWithSensitiveVariables() {
    String logs = sampleLog(20, "", "");
    Map<String, String> environment =
        Map.of(sensitiveName("SECRET"), canarySecret(), sensitiveName("TOKEN"), randomHex(16));

    assertThat(describe(environment, logs)).endsWith(logs.strip());
  }

  @Test
  void logWithoutCanaryComesOutWhole() {
    String logs = sampleLog(20, "", "");

    assertThat(describe(Map.of("PATH", "/usr/bin"), logs)).endsWith(logs.strip());
  }

  @Test
  void onlyTheLastFiftyLinesComeOut() {
    String logs =
        IntStream.rangeClosed(1, 70)
            .mapToObj(line -> "line " + line)
            .collect(Collectors.joining("\n"));

    String diagnostic = describe(Map.of(), logs);

    assertThat(diagnostic)
        .contains("Last 50 log lines")
        .contains("\nline 21\n")
        .endsWith("line 70");
    assertThat(diagnostic).doesNotContain("line 20\n");
  }

  @Test
  void emptyLogIsSaid() {
    assertThat(describe(Map.of(), "")).endsWith("(no log output)");
  }

  /**
   * Todo contêiner dos testes nasce com {@link ContainerStartup#waitingFor}, e nenhuma fonte de
   * teste define a espera nem o prazo de subida por conta própria.
   */
  @Test
  void everyTestContainerUsesTheCentralStartupTimeout() throws IOException {
    Path sources =
        Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
            .toAbsolutePath()
            .resolve("src/test/java");
    // As iscas das regras criam contêiner sem subir nenhum.
    Path baits = sources.resolve("archfixtures");
    Pattern creates =
        Pattern.compile(
            "new (GenericContainer<|PostgreSQLContainer\\(|LoopbackContainer\\(|LoopbackPostgres\\()");
    Pattern ownWait =
        Pattern.compile("withStartupTimeout(Seconds)?\\(|(?<!ContainerStartup)\\.waitingFor\\(");
    List<String> creators = new ArrayList<>();
    List<String> bypass = new ArrayList<>();
    try (Stream<Path> files = Files.walk(sources)) {
      for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
        String name = file.getFileName().toString();
        if (file.startsWith(baits)
            || file.getParent().endsWith(Path.of("io/github/okeimind/testing"))) {
          continue;
        }
        String source = Files.readString(file, StandardCharsets.UTF_8);
        if (creates.matcher(source).find()) {
          creators.add(name);
          if (!source.contains("ContainerStartup.waitingFor(")) {
            bypass.add(name + " creates a container without ContainerStartup.waitingFor");
          }
        }
        if (ownWait.matcher(source).find()) {
          bypass.add(name + " sets its own wait or startup timeout");
        }
      }
    }

    assertThat(creators)
        .contains(
            "StorageRoutingIT.java",
            "MigratedPostgres.java",
            "KeystorePostgres.java",
            "SeaweedFs.java");
    assertThat(bypass).isEmpty();
  }

  private static String describe(Map<String, String> environment, String logs) {
    return ContainerDiagnostics.describe(
        "image",
        "status=running",
        Duration.ofMinutes(5),
        Duration.ofMinutes(5),
        3,
        environment,
        logs);
  }

  /**
   * Log de exemplo do servidor S3. Com a chave e o segredo, uma linha traz os dois no formato
   * {@code NOME=valor} e outra traz o segredo solto no texto.
   */
  private static String sampleLog(int lines, String accessKey, String secretKey) {
    StringBuilder log = new StringBuilder();
    for (int line = 1; line <= lines; line++) {
      log.append("I1212 12:00:").append(line).append(" filer started on port 8888\n");
      if (line == lines / 2 && !secretKey.isEmpty()) {
        log.append("env AWS_ACCESS_KEY_ID=").append(accessKey);
        log.append(" AWS_SECRET_ACCESS_KEY=").append(secretKey).append('\n');
        log.append("loaded identity ").append(accessKey);
        log.append(" with credential ").append(secretKey).append(" for s3\n");
      }
    }
    return log.toString();
  }
}
