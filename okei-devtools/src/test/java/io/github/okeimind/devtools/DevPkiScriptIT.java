package io.github.okeimind.devtools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code scripts/dev-pki.sh} rodando numa cópia mínima do repositório (o script, o jar empacotado e
 * o {@code .gitignore}), em diretório temporário.
 */
class DevPkiScriptIT {

  @TempDir Path copy;

  private record Result(int exit, String output) {}

  @BeforeEach
  void copyRepository() throws IOException {
    Path root = PrivateKeyFiles.repositoryRoot();
    Path target = root.resolve("okei-devtools/target");
    Path jar;
    try (Stream<Path> files = Files.list(target)) {
      jar =
          files
              .filter(file -> file.getFileName().toString().matches("okei-devtools-.*\\.jar"))
              .findFirst()
              .orElseThrow(() -> new IllegalStateException("jar not packaged in " + target));
    }
    Path copyTarget = Files.createDirectories(copy.resolve("okei-devtools/target"));
    Files.copy(jar, copyTarget.resolve(jar.getFileName()));
    Path lib = Files.createDirectories(copyTarget.resolve("lib"));
    try (Stream<Path> dependencies = Files.list(target.resolve("lib"))) {
      for (Path dependency : dependencies.toList()) {
        Files.copy(dependency, lib.resolve(dependency.getFileName()));
      }
    }
    Path scripts = Files.createDirectories(copy.resolve("scripts"));
    Files.copy(root.resolve("scripts/dev-pki.sh"), scripts.resolve("dev-pki.sh"));
    Files.copy(root.resolve(".gitignore"), copy.resolve(".gitignore"));
  }

  private Result runScript(Map<String, String> environment, String... args) throws Exception {
    List<String> command = new ArrayList<>(List.of("bash", "scripts/dev-pki.sh"));
    command.addAll(List.of(args));
    ProcessBuilder builder = new ProcessBuilder(command).directory(copy.toFile());
    builder.redirectErrorStream(true);
    builder.environment().put("JAVA_HOME", System.getProperty("java.home"));
    builder.environment().remove("OKEI_DEVTOOLS_CRL_PORT");
    builder.environment().remove("OKEI_DEVTOOLS_CRL_HOST");
    builder.environment().remove("OKEI_PORT_CRL");
    builder.environment().putAll(environment);
    Process process = builder.start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertThat(process.waitFor(120, TimeUnit.SECONDS)).isTrue();
    return new Result(process.exitValue(), output);
  }

  private List<String> filesOutsideLocalDirectory() throws IOException {
    try (Stream<Path> paths = Files.walk(copy)) {
      return paths
          .filter(Files::isRegularFile)
          .map(copy::relativize)
          .filter(relative -> !relative.startsWith(".okei-local") && !relative.startsWith(".git"))
          .map(Path::toString)
          .sorted()
          .toList();
    }
  }

  private Result git(String... args) throws Exception {
    List<String> command = new ArrayList<>(List.of("git", "-C", copy.toString()));
    command.addAll(List.of(args));
    Process process;
    try {
      process = new ProcessBuilder(command).redirectErrorStream(true).start();
    } catch (IOException e) {
      return new Result(-1, e.getMessage());
    }
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
    return new Result(process.exitValue(), output);
  }

  @Test
  void scriptWritesOnlyInsideTheLocalDirectoryAndIsIdempotent() throws Exception {
    List<String> before = filesOutsideLocalDirectory();
    Path pki = copy.resolve(".okei-local/pki");

    Result first = runScript(Map.of());

    assertThat(first.exit()).as(first.output()).isZero();
    assertThat(PkiStore.exists(pki)).isTrue();
    assertThat(filesOutsideLocalDirectory()).isEqualTo(before);
    assertThat(PkiStore.read(pki).crlBaseUri()).hasToString("http://localhost:18319");
    byte[] caKeyStore = Files.readAllBytes(pki.resolve(PkiStore.CA_PKCS12));

    Result second = runScript(Map.of());

    assertThat(second.exit()).as(second.output()).isZero();
    assertThat(second.output()).contains("nada a fazer");
    assertThat(Files.readAllBytes(pki.resolve(PkiStore.CA_PKCS12))).isEqualTo(caKeyStore);
  }

  @Test
  void crlPortComesFromTheEnvironment() throws Exception {
    Result result = runScript(Map.of("OKEI_DEVTOOLS_CRL_PORT", "20999"));

    assertThat(result.exit()).as(result.output()).isZero();
    assertThat(PkiStore.read(copy.resolve(".okei-local/pki")).crlBaseUri().getPort())
        .isEqualTo(20999);
  }

  private void writePortsFile(String content) throws IOException {
    Path local = Files.createDirectories(copy.resolve(".okei-local"));
    Files.writeString(local.resolve("ports.env"), content);
  }

  private int materialCrlPort() throws IOException {
    return PkiStore.read(copy.resolve(".okei-local/pki")).crlBaseUri().getPort();
  }

  @Test
  void crlPortComesFromThePortsFileWithoutTheVariables() throws Exception {
    writePortsFile(
        "# portas\nCOMPOSE_PROJECT_NAME=okei-a\nOKEI_PORT_TSA=21015\nOKEI_PORT_CRL=21016\n");

    Result result = runScript(Map.of());

    assertThat(result.exit()).as(result.output()).isZero();
    assertThat(materialCrlPort()).isEqualTo(21016);
  }

  @Test
  void crlPortVariableBeatsThePortsFile() throws Exception {
    writePortsFile("OKEI_PORT_CRL=21016\n");

    Result result = runScript(Map.of("OKEI_DEVTOOLS_CRL_PORT", "21026"));

    assertThat(result.exit()).as(result.output()).isZero();
    assertThat(materialCrlPort()).isEqualTo(21026);
  }

  @Test
  void portVariableOfTheEnvironmentBeatsThePortsFile() throws Exception {
    writePortsFile("OKEI_PORT_CRL=21016\n");

    Result result = runScript(Map.of("OKEI_PORT_CRL", "21036"));

    assertThat(result.exit()).as(result.output()).isZero();
    assertThat(materialCrlPort()).isEqualTo(21036);
  }

  @Test
  void portsFileWithoutTheCrlPortKeepsTheDefault() throws Exception {
    writePortsFile("COMPOSE_PROJECT_NAME=okei-a\nOKEI_PORT_TSA=21015\n");

    Result result = runScript(Map.of());

    assertThat(result.exit()).as(result.output()).isZero();
    assertThat(materialCrlPort()).isEqualTo(18319);
  }

  @Test
  void invalidCrlPortInThePortsFileIsRefused() throws Exception {
    writePortsFile("OKEI_PORT_CRL=porta\n");

    Result result = runScript(Map.of());

    assertThat(result.exit()).isNotZero();
    assertThat(PkiStore.exists(copy.resolve(".okei-local/pki"))).isFalse();
  }

  @Test
  void crlHostComesFromTheEnvironment() throws Exception {
    Result result = runScript(Map.of("OKEI_DEVTOOLS_CRL_HOST", "okei-devtools"));

    assertThat(result.exit()).as(result.output()).isZero();
    TestPki pki = PkiStore.read(copy.resolve(".okei-local/pki"));
    assertThat(pki.crlBaseUri()).hasToString("http://okei-devtools:18319");
    assertThat(TestPkiGeneratorTest.crlUrls(pki.seal().certificate()))
        .containsExactly("http://okei-devtools:18319/crl/intermediate.crl");
  }

  @Test
  void invalidCrlHostFromTheEnvironmentIsRefused() throws Exception {
    Result result = runScript(Map.of("OKEI_DEVTOOLS_CRL_HOST", "http://okei-devtools"));

    assertThat(result.exit()).isEqualTo(2);
    assertThat(result.output()).contains("uso:");
    assertThat(copy.resolve(".okei-local/pki")).doesNotExist();
  }

  @Test
  void scriptRefusesUnknownArguments() throws Exception {
    Result result = runScript(Map.of(), "--dir", "/tmp");

    assertThat(result.exit()).isEqualTo(2);
    assertThat(copy.resolve(".okei-local")).doesNotExist();
  }

  @Test
  void jarOlderThanTheModuleSourcesIsRefused() throws Exception {
    Path jar = packagedJarInCopy();
    Path source = writeModuleSource();
    Files.setLastModifiedTime(jar, FileTime.from(Instant.now().minus(Duration.ofHours(1))));
    Files.setLastModifiedTime(source, FileTime.from(Instant.now()));

    Result result = runScript(Map.of());

    assertThat(result.exit()).isEqualTo(1);
    assertThat(result.output())
        .contains("mais antigo que os fontes do módulo")
        .contains("./mvnw -pl okei-devtools -am package");
    assertThat(copy.resolve(".okei-local")).doesNotExist();
  }

  @Test
  void jarNewerThanTheModuleSourcesIsUsed() throws Exception {
    Path jar = packagedJarInCopy();
    Path source = writeModuleSource();
    Files.setLastModifiedTime(source, FileTime.from(Instant.now().minus(Duration.ofHours(1))));
    Files.setLastModifiedTime(jar, FileTime.from(Instant.now()));

    Result result = runScript(Map.of());

    assertThat(result.exit()).as(result.output()).isZero();
    assertThat(PkiStore.exists(copy.resolve(".okei-local/pki"))).isTrue();
  }

  private Path packagedJarInCopy() throws IOException {
    try (Stream<Path> files = Files.list(copy.resolve("okei-devtools/target"))) {
      return files
          .filter(file -> file.getFileName().toString().endsWith(".jar"))
          .findFirst()
          .orElseThrow();
    }
  }

  private Path writeModuleSource() throws IOException {
    Path dir =
        Files.createDirectories(copy.resolve("okei-devtools/src/main/java/io/github/okeimind"));
    return Files.writeString(dir.resolve("Changed.java"), "class Changed {}\n");
  }

  @Test
  void generatedMaterialIsIgnoredByGit() throws Exception {
    assumeTrue(git("init", "-q").exit() == 0, "git indisponível");
    assertThat(runScript(Map.of()).exit()).isZero();

    assertThat(git("check-ignore", "-q", ".okei-local/").exit()).isZero();
    Result status = git("status", "--porcelain", "--untracked-files=all");
    assertThat(status.exit()).isZero();
    assertThat(status.output()).doesNotContain(".okei-local").contains("scripts/dev-pki.sh");
  }
}
