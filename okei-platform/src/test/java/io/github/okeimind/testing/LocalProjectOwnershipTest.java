package io.github.okeimind.testing;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.testing.LocalPorts.Port;
import io.github.okeimind.testing.LocalProjectOwnership.Docker;
import io.github.okeimind.testing.LocalProjectOwnership.Listener;
import io.github.okeimind.testing.LocalProjectOwnership.Result;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Conferência do dono das portas do ambiente local e da porta da LCR do material da PKI, com a
 * saída do Docker e o material simulados em texto.
 */
class LocalProjectOwnershipTest {

  private static final LocalPorts PORTS =
      LocalPorts.resolve(
          name -> null,
          name -> null,
          Map.of(
              "COMPOSE_PROJECT_NAME", "okei-a",
              "OKEI_PORT_POSTGRES", "21000",
              "OKEI_PORT_S3", "21002",
              "OKEI_PORT_CRL", "21006"),
          Path.of("/repositorio"));

  private static final List<Port> NEEDED = List.of(Port.POSTGRES, Port.S3);

  private static Docker docker(Map<Integer, String> outputs) {
    return port -> Optional.of(outputs.getOrDefault(port, ""));
  }

  private static Listener answering() {
    return port -> true;
  }

  private static Listener closed() {
    return port -> false;
  }

  @Test
  void portsOfTheExpectedProjectPass() {
    Result result =
        LocalProjectOwnership.check(
            PORTS,
            NEEDED,
            docker(Map.of(21000, "okei-a\tpostgres\n", 21002, "okei-a\tseaweedfs\n")),
            answering());

    assertThat(result.problems()).isEmpty();
    assertThat(result.missing()).isEmpty();
    assertThat(result.unverified()).isEmpty();
  }

  @Test
  void portOfAnotherProjectFailsWithTheFixedMessage() {
    Result result =
        LocalProjectOwnership.check(
            PORTS,
            NEEDED,
            docker(Map.of(21000, "okei-b\tpostgres\n", 21002, "okei-a\tseaweedfs\n")),
            answering());

    assertThat(result.problems())
        .containsExactly(
            "a porta 21000 do postgres pertence ao projeto okei-b e não ao projeto okei-a;"
                + " defina OKEI_PORT_POSTGRES ou use outro projeto");
  }

  @Test
  void anyForeignPublisherOfThePortFails() {
    Result result =
        LocalProjectOwnership.check(
            PORTS,
            List.of(Port.POSTGRES),
            docker(Map.of(21000, "okei-a\tpostgres\nokei-b\tpostgres\n")),
            answering());

    assertThat(result.problems()).singleElement().asString().contains("projeto okei-b");
  }

  @Test
  void containerOutsideComposeCountsAsAnotherProject() {
    Result result =
        LocalProjectOwnership.check(
            PORTS, List.of(Port.POSTGRES), docker(Map.of(21000, "\t\n")), answering());

    assertThat(result.problems())
        .singleElement()
        .asString()
        .contains("pertence ao projeto (sem projeto do Compose) e não ao projeto okei-a");
  }

  @Test
  void portOfAnotherServiceOfTheSameProjectFails() {
    Result result =
        LocalProjectOwnership.check(
            PORTS,
            List.of(Port.POSTGRES),
            docker(Map.of(21000, "okei-a\tseaweedfs\n")),
            answering());

    assertThat(result.problems())
        .containsExactly(
            "a porta 21000 do postgres pertence ao serviço seaweedfs do projeto okei-a;"
                + " confira OKEI_PORT_POSTGRES");
  }

  @Test
  void portAnsweredByAProcessOutsideDockerFailsWithItsOwnMessage() {
    Result result =
        LocalProjectOwnership.check(PORTS, List.of(Port.S3), docker(Map.of()), answering());

    assertThat(result.problems())
        .containsExactly(
            "a porta 21002 do seaweedfs responde, mas nenhum contêiner do Docker a publica;"
                + " defina OKEI_PORT_S3 ou libere a porta");
  }

  @Test
  void closedPortWithoutContainerIsMissing() {
    Result result = LocalProjectOwnership.check(PORTS, NEEDED, docker(Map.of()), closed());

    assertThat(result.problems()).isEmpty();
    assertThat(result.missing()).containsExactly("127.0.0.1:21000", "127.0.0.1:21002");
    assertThat(result.anyAnswering(NEEDED.size())).isFalse();
  }

  @Test
  void ownContainerThatDoesNotAnswerYetIsMissing() {
    Result result =
        LocalProjectOwnership.check(
            PORTS, List.of(Port.POSTGRES), docker(Map.of(21000, "okei-a\tpostgres\n")), closed());

    assertThat(result.problems()).isEmpty();
    assertThat(result.missing()).containsExactly("127.0.0.1:21000");
  }

  @Test
  void withoutDockerTheSocketDecidesAndThePortIsUnverified() {
    Docker unavailable = port -> Optional.empty();

    Result open = LocalProjectOwnership.check(PORTS, NEEDED, unavailable, answering());
    Result down = LocalProjectOwnership.check(PORTS, NEEDED, unavailable, closed());

    assertThat(open.problems()).isEmpty();
    assertThat(open.missing()).isEmpty();
    assertThat(open.unverified()).containsExactly("127.0.0.1:21000", "127.0.0.1:21002");
    assertThat(down.missing()).containsExactly("127.0.0.1:21000", "127.0.0.1:21002");
  }

  @Test
  void messageNeverCarriesWhatComesAfterTheRequestedFields() {
    String canary = "OKEI_DB_ADMIN_PASSWORD=" + UUID.randomUUID();
    Result result =
        LocalProjectOwnership.check(
            PORTS,
            List.of(Port.POSTGRES),
            docker(Map.of(21000, "okei-b\tpostgres\t" + canary + "\n")),
            answering());

    assertThat(result.problems()).singleElement().asString().doesNotContain(canary, "PASSWORD");
  }

  @Test
  void dockerQueryOnlyListsTheComposeLabelsOfThePublishedPort() {
    assertThat(LocalProjectOwnership.command(21000))
        .containsExactly(
            "docker", "ps", "--filter", "publish=21000", "--format", LocalProjectOwnership.FORMAT);
    assertThat(String.join(" ", LocalProjectOwnership.command(21000)))
        .doesNotContain("sudo", "inspect", ".Env", ".Config", "json");
    assertThat(LocalProjectOwnership.FORMAT)
        .isEqualTo(
            "{{.Label \"com.docker.compose.project\"}}\t{{.Label \"com.docker.compose.service\"}}");
  }

  // Porta da LCR do material da PKI

  private static Properties material(String crlBaseUrl) {
    Properties properties = new Properties();
    properties.setProperty("crl.base-url", crlBaseUrl);
    return properties;
  }

  @Test
  void materialWithTheCrlPortOfThePortsFilePasses() {
    assertThat(LocalProjectOwnership.crlPortMismatch(material("http://localhost:21006"), PORTS))
        .isEmpty();
  }

  @Test
  void materialWithAnotherCrlPortFailsWithTheFixedMessage() {
    assertThat(LocalProjectOwnership.crlPortMismatch(material("http://localhost:21016"), PORTS))
        .hasValue(
            "o material da PKI grava a LCR na porta 21016 e o ports.env pede 21006;"
                + " rode scripts/dev-pki.sh --force");
  }

  @Test
  void materialWithTheDefaultCrlPortFailsWhenThePortsFileAsksForAnother() {
    String defaultPort = String.valueOf(Port.CRL.defaultPort());

    assertThat(
            LocalProjectOwnership.crlPortMismatch(
                material("http://localhost:" + defaultPort), PORTS))
        .hasValueSatisfying(message ->
            assertThat(message).contains("porta " + defaultPort + " e o ports.env pede 21006"));
  }

  @Test
  void materialWithoutAReadableCrlPortFails() {
    assertThat(LocalProjectOwnership.crlPortMismatch(material("http://localhost"), PORTS))
        .hasValueSatisfying(message -> assertThat(message).contains("(sem porta)"));
    assertThat(LocalProjectOwnership.crlPortMismatch(new Properties(), PORTS)).isPresent();
    assertThat(LocalProjectOwnership.crlPortMismatch(material("http://[x"), PORTS))
        .hasValueSatisfying(message -> assertThat(message).contains("(ilegível)"));
  }
}
