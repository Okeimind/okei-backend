package io.github.okeimind.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.testing.LocalPorts.Port;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Ordem de leitura das portas do ambiente local, recusa de porta inválida e nome do projeto. */
class LocalPortsTest {

  private static final Path ROOT = Path.of("/repositorios/Okei Backend.WT_1");

  @TempDir Path dir;

  private static Function<String, @Nullable String> none() {
    return name -> null;
  }

  private static Function<String, @Nullable String> only(String name, String value) {
    return key -> key.equals(name) ? value : null;
  }

  @Test
  void withNothingDefinedEveryPortIsTheComposeDefault() {
    LocalPorts ports = LocalPorts.resolve(none(), none(), Map.of(), ROOT);

    for (Port port : Port.values()) {
      assertThat(ports.port(port)).as(port.variable()).isEqualTo(port.defaultPort());
    }
  }

  @Test
  void propertyBeatsEnvironmentWhichBeatsTheFileWhichBeatsTheDefault() {
    Map<String, String> file = Map.of("OKEI_PORT_POSTGRES", "21000", "OKEI_PORT_S3", "21002");

    assertThat(LocalPorts.resolve(none(), none(), file, ROOT).port(Port.POSTGRES)).isEqualTo(21000);
    assertThat(
            LocalPorts.resolve(none(), only("OKEI_PORT_POSTGRES", "21100"), file, ROOT)
                .port(Port.POSTGRES))
        .isEqualTo(21100);
    LocalPorts all =
        LocalPorts.resolve(
            only("okei.local.port.postgres", "21200"),
            only("OKEI_PORT_POSTGRES", "21100"),
            file,
            ROOT);
    assertThat(all.port(Port.POSTGRES)).isEqualTo(21200);
    assertThat(all.port(Port.S3)).isEqualTo(21002);
    assertThat(all.port(Port.KEYSTORE)).isEqualTo(Port.KEYSTORE.defaultPort());
  }

  @Test
  void blankValuesCountAsAbsent() {
    LocalPorts ports =
        LocalPorts.resolve(
            only("okei.local.port.crl", " "),
            only("OKEI_PORT_CRL", ""),
            Map.of("OKEI_PORT_CRL", "21006"),
            ROOT);

    assertThat(ports.port(Port.CRL)).isEqualTo(21006);
  }

  @ParameterizedTest
  @ValueSource(strings = {"0", "65536", "99999", "abc", "-1", "1e3", "123456", "21000x"})
  void invalidPortIsRefusedNamingTheVariableAndNotTheValue(String value) {
    for (Map<String, String> file :
        java.util.List.of(Map.of("OKEI_PORT_TSA", value), Map.<String, String>of())) {
      Function<String, @Nullable String> environment =
          file.isEmpty() ? only("OKEI_PORT_TSA", value) : none();
      assertThatThrownBy(() -> LocalPorts.resolve(none(), environment, file, ROOT))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("OKEI_PORT_TSA")
          .hasMessageContaining("okei.local.port.tsa")
          .hasMessageNotContaining(value);
    }
  }

  @Test
  void twoVariablesWithTheSamePortAreRefused() {
    Map<String, String> file = Map.of("OKEI_PORT_SMTP", "21003", "OKEI_PORT_MAILPIT", "21003");

    assertThatThrownBy(() -> LocalPorts.resolve(none(), none(), file, ROOT))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("OKEI_PORT_SMTP")
        .hasMessageContaining("OKEI_PORT_MAILPIT");
  }

  @Test
  void aPortEqualToTheDefaultOfAnotherIsRefused() {
    Map<String, String> file =
        Map.of("OKEI_PORT_KEYSTORE", String.valueOf(Port.POSTGRES.defaultPort()));

    assertThatThrownBy(() -> LocalPorts.resolve(none(), none(), file, ROOT))
        .hasMessageContaining("OKEI_PORT_POSTGRES")
        .hasMessageContaining("OKEI_PORT_KEYSTORE");
  }

  @Test
  void projectComesFromTheEnvironmentThenTheFileThenTheDirectory() {
    Map<String, String> file = Map.of("COMPOSE_PROJECT_NAME", "okei-a");

    assertThat(LocalPorts.resolve(none(), none(), Map.of(), ROOT).project())
        .isEqualTo("okeibackendwt_1");
    assertThat(LocalPorts.resolve(none(), none(), file, ROOT).project()).isEqualTo("okei-a");
    assertThat(
            LocalPorts.resolve(none(), only("COMPOSE_PROJECT_NAME", "okei-b"), file, ROOT)
                .project())
        .isEqualTo("okei-b");
  }

  @Test
  void projectNameIsNormalizedLikeCompose() {
    assertThat(LocalPorts.normalizeProjectName("okei-backend-wt32")).isEqualTo("okei-backend-wt32");
    assertThat(LocalPorts.normalizeProjectName("Okei Backend")).isEqualTo("okeibackend");
    assertThat(LocalPorts.normalizeProjectName("_-okei.b")).isEqualTo("okeib");
  }

  @Test
  void theFileIsReadWithoutCommentsAndAMissingFileIsEmpty() throws Exception {
    Path file =
        Files.writeString(
            dir.resolve("ports.env"),
            "# gerado\n\nCOMPOSE_PROJECT_NAME=okei-a\nOKEI_PORT_CRL=21006\n");

    assertThat(LocalPorts.readFile(file))
        .containsOnly(
            Map.entry("COMPOSE_PROJECT_NAME", "okei-a"), Map.entry("OKEI_PORT_CRL", "21006"));
    assertThat(LocalPorts.readFile(dir.resolve("ausente.env"))).isEmpty();
  }

  @Test
  void ofReadsThePortsFileOfTheRepository() throws Exception {
    Files.createDirectories(dir.resolve(".okei-local"));
    Files.writeString(dir.resolve(LocalPorts.FILE), "OKEI_PORT_MAILPIT=21004\n");

    LocalPorts ports = LocalPorts.of(dir);

    if (System.getenv("OKEI_PORT_MAILPIT") == null
        && System.getProperty("okei.local.port.mailpit") == null) {
      assertThat(ports.port(Port.MAILPIT)).isEqualTo(21004);
    }
    assertThat(ports.asVariables()).containsKeys("OKEI_PORT_MAILPIT", "OKEI_PORT_CRL");
  }

  @Test
  void variableAndPropertyNamesFollowThePortName() {
    assertThat(Port.CRL.variable()).isEqualTo("OKEI_PORT_CRL");
    assertThat(Port.CRL.property()).isEqualTo("okei.local.port.crl");
    assertThat(Port.KEYSTORE.service()).isEqualTo("postgres-keystore");
  }
}
