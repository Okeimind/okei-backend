package io.github.okeimind.devtools;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** O jar empacotado, rodando como processo: opções de rede, saída do {@code serve} e erros. */
class DevPkiJarIT {

  @TempDir Path temp;

  private record Result(int exit, String output) {}

  private static Path jar() throws IOException {
    Path target = PrivateKeyFiles.repositoryRoot().resolve("okei-devtools/target");
    try (Stream<Path> files = Files.list(target)) {
      return files
          .filter(file ->
              file.getFileName().toString().matches("okei-devtools-[^-]+(-SNAPSHOT)?\\.jar"))
          .findFirst()
          .orElseThrow(() -> new IllegalStateException("jar not packaged in " + target));
    }
  }

  private static List<String> command(String... args) throws IOException {
    List<String> command =
        new ArrayList<>(
            List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar",
                jar().toString()));
    command.addAll(List.of(args));
    return command;
  }

  private static Result run(String... args) throws Exception {
    Process process = new ProcessBuilder(command(args)).redirectErrorStream(true).start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
    return new Result(process.exitValue(), output);
  }

  private static int freePort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      return socket.getLocalPort();
    }
  }

  private Path generatedMaterial() throws IOException {
    Path dir = temp.resolve("pki");
    PrintStream quiet = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    DevPkiMain.generate(dir, freePort(), false, Clock.systemUTC(), quiet);
    return dir;
  }

  /** Sobe o {@code serve}, lê as duas linhas de endereço e encerra o processo. */
  private static List<String> serveOutput(String... args) throws Exception {
    Process process = new ProcessBuilder(command(args)).redirectErrorStream(true).start();
    try (BufferedReader reader =
        new BufferedReader(
            new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
      List<String> lines = new ArrayList<>();
      String line;
      while (lines.size() < 2 && (line = reader.readLine()) != null) {
        lines.add(line);
      }
      return lines;
    } finally {
      process.destroy();
      assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  void serveListensOnLoopbackByDefault() throws Exception {
    Path dir = generatedMaterial();
    int tsaPort = freePort();

    List<String> lines =
        serveOutput("serve", "--dir", dir.toString(), "--tsa-port", String.valueOf(tsaPort));

    assertThat(lines).hasSize(2);
    assertThat(lines.get(0)).startsWith("TSA escutando em 127.0.0.1:" + tsaPort);
    assertThat(lines.get(1))
        .startsWith("LCR escutando em 127.0.0.1:")
        .contains("URL nos certificados: http://localhost:");
  }

  @Test
  void serveWithBindAnyListensOnAllInterfaces() throws Exception {
    Path dir = generatedMaterial();
    int tsaPort = freePort();

    List<String> lines =
        serveOutput(
            "serve",
            "--dir",
            dir.toString(),
            "--bind",
            "0.0.0.0",
            "--tsa-port",
            String.valueOf(tsaPort));

    assertThat(lines).hasSize(2);
    assertThat(lines.get(0)).startsWith("TSA escutando em 0.0.0.0:" + tsaPort);
    assertThat(lines.get(1)).startsWith("LCR escutando em 0.0.0.0:");
  }

  @Test
  void invalidBindExitsWithUsage() throws Exception {
    Result result = run("serve", "--dir", temp.toString(), "--bind", "localhost");

    assertThat(result.exit()).isNotZero();
    assertThat(result.output()).contains("uso:");
  }

  @Test
  void invalidCrlHostExitsWithUsage() throws Exception {
    Path dir = temp.resolve("pki");

    Result result = run("generate", "--dir", dir.toString(), "--crl-host", "okei-devtools:18319");

    assertThat(result.exit()).isNotZero();
    assertThat(result.output()).contains("uso:");
    assertThat(dir).doesNotExist();
  }
}
