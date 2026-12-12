package io.github.okeimind.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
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
    Pattern creates = Pattern.compile("new (GenericContainer<|PostgreSQLContainer\\()");
    Pattern ownWait =
        Pattern.compile("withStartupTimeout(Seconds)?\\(|(?<!ContainerStartup)\\.waitingFor\\(");
    List<String> creators = new ArrayList<>();
    List<String> bypass = new ArrayList<>();
    try (Stream<Path> files = Files.walk(sources)) {
      for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
        String name = file.getFileName().toString();
        if (file.getParent().endsWith(Path.of("io/github/okeimind/testing"))) {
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
        .contains("StorageRoutingIT.java", "MigratedPostgres.java", "KeystorePostgres.java");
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
