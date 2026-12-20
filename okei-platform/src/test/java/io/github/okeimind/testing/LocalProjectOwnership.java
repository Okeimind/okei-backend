package io.github.okeimind.testing;

import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.abort;

import io.github.okeimind.testing.LocalPorts.Port;
import java.io.IOException;
import java.io.Reader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/**
 * Confere, antes de qualquer conexão com senha, que o ambiente nas portas do {@link LocalPorts} é o
 * do projeto do Compose deste clone ou worktree.
 *
 * <p>O dono de cada porta vem do Docker, pelo rótulo {@code com.docker.compose.project} que o
 * Compose grava em cada contêiner, com {@code docker ps --filter publish=<porta> --format} e só os
 * rótulos de projeto e de serviço: sem privilégio, sem {@code docker inspect} e sem ler o ambiente
 * do contêiner. Sem o Docker na máquina, a conferência cai na abertura do {@link Socket} e avisa.
 *
 * <p>Confere também que a porta da LCR gravada no material da PKI é a do {@code ports.env}.
 */
public final class LocalProjectOwnership {

  /** Campos pedidos ao {@code docker ps}: projeto e serviço do Compose, separados por tabulação. */
  public static final String FORMAT =
      "{{.Label \"com.docker.compose.project\"}}\t{{.Label \"com.docker.compose.service\"}}";

  private static final long DOCKER_TIMEOUT_SECONDS = 15;

  /** Saída do {@code docker ps} para a porta, ou vazio quando o Docker não responde. */
  @FunctionalInterface
  public interface Docker {
    Optional<String> publishersOf(int port);
  }

  /** Se algum processo atende na porta, em {@code 127.0.0.1}. */
  @FunctionalInterface
  public interface Listener {
    boolean answers(int port);
  }

  /**
   * Resultado da conferência: problemas que impedem o teste, portas que não respondem e portas que
   * respondem sem dono conferido, porque o Docker não respondeu.
   */
  public record Result(List<String> problems, List<String> missing, List<String> unverified) {

    public boolean anyAnswering(int checked) {
      return missing.size() < checked;
    }
  }

  private LocalProjectOwnership() {}

  /** Comando do Docker para a porta. */
  public static List<String> command(int port) {
    return List.of("docker", "ps", "--filter", "publish=" + port, "--format", FORMAT);
  }

  /** Confere o dono de cada porta pedida. */
  public static Result check(
      LocalPorts ports, List<Port> needed, Docker docker, Listener listener) {
    List<String> problems = new ArrayList<>();
    List<String> missing = new ArrayList<>();
    List<String> unverified = new ArrayList<>();
    for (Port port : needed) {
      int number = ports.port(port);
      Optional<String> output = docker.publishersOf(number);
      if (output.isEmpty()) {
        if (listener.answers(number)) {
          unverified.add("127.0.0.1:" + number);
        } else {
          missing.add("127.0.0.1:" + number);
        }
        continue;
      }
      List<String[]> publishers =
          output
              .get()
              .lines()
              .filter(line -> !line.isEmpty())
              .map(line -> line.split("\t", -1))
              .toList();
      if (publishers.isEmpty()) {
        if (listener.answers(number)) {
          problems.add(
              "a porta "
                  + number
                  + " do "
                  + port.service()
                  + " responde, mas nenhum contêiner do Docker a publica; defina "
                  + port.variable()
                  + " ou libere a porta");
        } else {
          missing.add("127.0.0.1:" + number);
        }
        continue;
      }
      String problem = null;
      for (String[] publisher : publishers) {
        String project = publisher[0].strip();
        String service = publisher.length > 1 ? publisher[1].strip() : "";
        if (!project.equals(ports.project())) {
          problem =
              "a porta "
                  + number
                  + " do "
                  + port.service()
                  + " pertence ao projeto "
                  + (project.isEmpty() ? "(sem projeto do Compose)" : project)
                  + " e não ao projeto "
                  + ports.project()
                  + "; defina "
                  + port.variable()
                  + " ou use outro projeto";
          break;
        }
        if (!service.equals(port.service())) {
          problem =
              "a porta "
                  + number
                  + " do "
                  + port.service()
                  + " pertence ao serviço "
                  + service
                  + " do projeto "
                  + project
                  + "; confira "
                  + port.variable();
          break;
        }
      }
      if (problem != null) {
        problems.add(problem);
      } else if (!listener.answers(number)) {
        missing.add("127.0.0.1:" + number);
      }
    }
    return new Result(problems, missing, unverified);
  }

  /**
   * Diferença entre a porta da LCR gravada no material ({@code crl.base-url} do {@code
   * pki.properties}) e a de {@code OKEI_PORT_CRL}, ou vazio quando as duas são iguais.
   */
  public static Optional<String> crlPortMismatch(Properties material, LocalPorts ports) {
    String expected = String.valueOf(ports.port(Port.CRL));
    String recorded;
    try {
      URI base = URI.create(material.getProperty("crl.base-url", ""));
      recorded = base.getPort() > 0 ? String.valueOf(base.getPort()) : "(sem porta)";
    } catch (IllegalArgumentException e) {
      recorded = "(ilegível)";
    }
    if (recorded.equals(expected)) {
      return Optional.empty();
    }
    return Optional.of(
        "o material da PKI grava a LCR na porta "
            + recorded
            + " e o ports.env pede "
            + expected
            + "; rode scripts/dev-pki.sh --force");
  }

  /** Docker da máquina, pelo CLI; vazio quando o CLI falta, o daemon não responde ou demora. */
  public static Optional<String> dockerPs(int port) {
    Path output = null;
    Process process = null;
    try {
      output = Files.createTempFile("okei-docker-ps", ".txt");
      process =
          new ProcessBuilder(command(port))
              .redirectOutput(output.toFile())
              .redirectError(ProcessBuilder.Redirect.DISCARD)
              .start();
      if (!process.waitFor(DOCKER_TIMEOUT_SECONDS, TimeUnit.SECONDS) || process.exitValue() != 0) {
        return Optional.empty();
      }
      return Optional.of(Files.readString(output, StandardCharsets.UTF_8));
    } catch (IOException e) {
      return Optional.empty();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Optional.empty();
    } finally {
      if (process != null) {
        process.destroyForcibly();
      }
      if (output != null) {
        try {
          Files.deleteIfExists(output);
        } catch (IOException e) {
          // arquivo temporário do sistema; sobra só a saída do docker ps, sem segredo
        }
      }
    }
  }

  /** Abre e fecha uma conexão TCP em {@code 127.0.0.1}. */
  public static boolean socketAnswers(int port) {
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 500);
      return true;
    } catch (IOException e) {
      return false;
    }
  }

  /**
   * Pré-condição dos testes que falam com o Compose: falha quando uma porta é de outro projeto ou
   * de um processo fora do Docker e quando o material da PKI grava outra porta de LCR; pula com
   * aviso, ou falha com {@code -Dokei.local.required=true}, quando falta arquivo ou porta.
   *
   * @param requiredFiles arquivos de {@code .okei-local/} que o teste usa
   * @param checkPkiMaterial se o teste baixa a LCR do material
   */
  public static void requireComposeEnvironment(
      String testName,
      Path repositoryRoot,
      LocalPorts ports,
      List<Port> needed,
      List<String> requiredFiles,
      boolean checkPkiMaterial) {
    Path local = repositoryRoot.resolve(".okei-local");
    List<String> missing = new ArrayList<>();
    for (String file : requiredFiles) {
      if (!Files.isRegularFile(local.resolve(file))) {
        missing.add(".okei-local/" + file);
      }
    }
    Result result =
        check(ports, needed, LocalProjectOwnership::dockerPs, LocalProjectOwnership::socketAnswers);
    if (!result.problems().isEmpty()) {
      fail(testName + ": " + String.join("; ", result.problems()));
    }
    Path material = local.resolve("pki/pki.properties");
    if (checkPkiMaterial && Files.isRegularFile(material) && result.anyAnswering(needed.size())) {
      Properties properties = new Properties();
      try (Reader in = Files.newBufferedReader(material, StandardCharsets.UTF_8)) {
        properties.load(in);
      } catch (IOException e) {
        fail(testName + ": não foi possível ler .okei-local/pki/pki.properties");
      }
      crlPortMismatch(properties, ports).ifPresent(message -> fail(testName + ": " + message));
    }
    missing.addAll(result.missing());
    if (!missing.isEmpty()) {
      String message =
          "Ambiente local fora do ar (faltam "
              + missing
              + "). Rode scripts/dev-credentials.sh, scripts/dev-ports.sh, scripts/dev-pki.sh e"
              + " docker compose --env-file .okei-local/ports.env up -d --wait.";
      if (Boolean.getBoolean("okei.local.required")) {
        fail(message);
      }
      System.err.println(testName + " pulado: " + message);
      abort(message);
    }
    if (!result.unverified().isEmpty()) {
      System.err.println(
          testName
              + ": Docker indisponível; o dono de "
              + result.unverified()
              + " não foi conferido, só a conexão TCP.");
    }
  }
}
