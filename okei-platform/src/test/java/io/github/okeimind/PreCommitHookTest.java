package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Exercita scripts/pre-commit.sh, instalado por scripts/install-hooks.sh, num repositório git
 * temporário com uma lista temporária de um termo gerado no teste. Precisa de git, bash e gitleaks
 * no PATH; sem o gitleaks o teste é pulado (o CI instala o gitleaks antes do build).
 */
class PreCommitHookTest {

  private static Path scripts;

  @TempDir Path repo;
  @TempDir Path outside;

  private String term;
  private Path termsFile;

  record Result(int exitCode, String output) {}

  @BeforeAll
  static void locateScripts() {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    scripts = module.toAbsolutePath().getParent().resolve("scripts");
  }

  @BeforeEach
  void createRepositoryWithHook() throws Exception {
    assumeTrue(onPath("git"), "git não está no PATH");
    assumeTrue(onPath("gitleaks"), "gitleaks não está no PATH");

    term = "isca" + UUID.randomUUID().toString().replace("-", "");
    termsFile = outside.resolve("termos.txt");
    Files.writeString(termsFile, "# lista de teste\n\n" + term + "\n", StandardCharsets.UTF_8);

    assertThat(run(List.of("git", "init", "-q", "-b", "main")).exitCode()).isZero();
    Files.writeString(repo.resolve("README.md"), "teste\n");
    assertThat(run(List.of("git", "add", "README.md")).exitCode()).isZero();
    assertThat(run(List.of("git", "commit", "-q", "-m", "inicial")).exitCode()).isZero();

    Result install = run(List.of("bash", scripts.resolve("install-hooks.sh").toString()));
    assertThat(install.exitCode()).as(install.output()).isZero();
  }

  @Test
  void blocksCommitWithForbiddenTermInContent() throws Exception {
    Files.writeString(repo.resolve("nota.txt"), "linha com " + term.toUpperCase() + " no meio\n");

    Result commit = stageAndCommit("nota.txt");

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output()).contains("termo proibido no conteúdo de nota.txt");
    assertThat(lastCommitSubject()).isEqualTo("inicial");
  }

  @Test
  void blocksCommitWithForbiddenTermInFileName() throws Exception {
    String name = "dados-" + term + ".txt";
    Files.writeString(repo.resolve(name), "conteúdo neutro\n");

    Result commit = stageAndCommit(name);

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output()).contains("termo proibido no nome do arquivo");
  }

  @Test
  void blocksCommitWithForbiddenTermInAuthor() throws Exception {
    Files.writeString(repo.resolve("nota.txt"), "conteúdo neutro\n");
    assertThat(run(List.of("git", "add", "nota.txt")).exitCode()).isZero();

    Result commit =
        run(
            List.of("git", "commit", "-m", "teste"),
            Map.of("GIT_AUTHOR_NAME", "Pessoa " + term, "GIT_AUTHOR_EMAIL", "autor@example.com"));

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output()).contains("termo proibido em GIT_AUTHOR_IDENT");
  }

  @Test
  void blocksCommitWithSecretFoundByGitleaks() throws Exception {
    Files.writeString(repo.resolve("config.txt"), "aws_access_key_id = " + fakeAwsKey() + "\n");

    Result commit = stageAndCommit("config.txt");

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output()).contains("o gitleaks encontrou um possível segredo");
  }

  @Test
  void allowsCleanCommit() throws Exception {
    Files.writeString(repo.resolve("nota.txt"), "conteúdo neutro\n");

    Result commit = stageAndCommit("nota.txt");

    assertThat(commit.exitCode()).as(commit.output()).isZero();
    assertThat(lastCommitSubject()).isEqualTo("teste");
  }

  @Test
  void failsWithoutTermsList() throws Exception {
    Files.writeString(repo.resolve("nota.txt"), "conteúdo neutro\n");
    assertThat(run(List.of("git", "add", "nota.txt")).exitCode()).isZero();

    Result commit =
        run(List.of("git", "commit", "-m", "teste"), Map.of("OKEI_FORBIDDEN_TERMS_FILE", ""));

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output()).contains("defina OKEI_FORBIDDEN_TERMS_FILE");
  }

  private Result stageAndCommit(String file) throws Exception {
    assertThat(run(List.of("git", "add", "--", file)).exitCode()).isZero();
    return run(List.of("git", "commit", "-m", "teste"));
  }

  private String lastCommitSubject() throws Exception {
    return run(List.of("git", "log", "-1", "--format=%s")).output().strip();
  }

  /** Chave no formato de um access key id da AWS, gerada a cada execução. */
  private static String fakeAwsKey() {
    String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    SecureRandom random = new SecureRandom();
    StringBuilder key = new StringBuilder("AK").append("IA");
    for (int i = 0; i < 16; i++) {
      key.append(alphabet.charAt(random.nextInt(alphabet.length())));
    }
    return key.toString();
  }

  private Result run(List<String> command) throws Exception {
    return run(command, Map.of());
  }

  private Result run(List<String> command, Map<String, String> extraEnv) throws Exception {
    ProcessBuilder builder = new ProcessBuilder(new ArrayList<>(command));
    builder.directory(repo.toFile());
    builder.redirectErrorStream(true);
    Map<String, String> env = builder.environment();
    env.put("GIT_CONFIG_GLOBAL", outside.resolve("gitconfig-vazio").toString());
    env.put("GIT_CONFIG_NOSYSTEM", "1");
    env.put("GIT_AUTHOR_NAME", "Teste");
    env.put("GIT_AUTHOR_EMAIL", "teste@example.com");
    env.put("GIT_COMMITTER_NAME", "Teste");
    env.put("GIT_COMMITTER_EMAIL", "teste@example.com");
    env.put("OKEI_FORBIDDEN_TERMS_FILE", termsFile == null ? "" : termsFile.toString());
    env.putAll(extraEnv);

    Process process = builder.start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    if (!process.waitFor(60, TimeUnit.SECONDS)) {
      process.destroyForcibly();
      throw new IOException("Comando não terminou: " + command);
    }
    return new Result(process.exitValue(), output);
  }

  private static boolean onPath(String executable) {
    String path = System.getenv("PATH");
    if (path == null) {
      return false;
    }
    for (String dir : path.split(File.pathSeparator)) {
      if (Files.isExecutable(Path.of(dir).resolve(executable))) {
        return true;
      }
    }
    return false;
  }
}
