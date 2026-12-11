package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Exercita scripts/scan-forbidden-terms.sh num repositório git temporário, com uma lista temporária
 * de um termo gerado no teste. Precisa de git e bash no PATH.
 */
class ForbiddenTermsScanTest {

  private static Path script;

  @TempDir Path repo;
  @TempDir Path outside;

  private String term;
  private Path termsFile;

  record Result(int exitCode, String output) {}

  @BeforeAll
  static void locateScript() {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    script = module.toAbsolutePath().getParent().resolve("scripts/scan-forbidden-terms.sh");
  }

  @BeforeEach
  void createRepository() throws Exception {
    assumeTrue(onPath("git"), "git não está no PATH");

    term = "isca" + UUID.randomUUID().toString().replace("-", "");
    termsFile = outside.resolve("termos.txt");
    Files.writeString(termsFile, "# lista de teste\n\n" + term + "\n", StandardCharsets.UTF_8);

    git("init", "-q", "-b", "main");
    commitFile("README.md", "teste\n", "docs: inicial");
  }

  @Test
  void passesOnCleanRepository() throws Exception {
    Result scan = scan();

    assertThat(scan.exitCode()).as(scan.output()).isZero();
    assertThat(scan.output()).contains("Nenhum termo proibido encontrado.");
  }

  @Test
  void findsTermRemovedFromTreeButKeptInHistory() throws Exception {
    commitFile("nota.txt", "texto com " + term + "\n", "docs: nota");
    String added = head();
    commitFile("nota.txt", "texto neutro\n", "docs: limpar nota");

    Result scan = scan();

    assertThat(scan.exitCode()).isEqualTo(1);
    assertThat(scan.output()).contains("commit " + added + ": linhas adicionadas");
    assertThat(scan.output()).doesNotContain("HEAD: conteúdo");
    assertTermNotPrinted(scan);
  }

  @Test
  void findsTermInTreeFileNameMessageAuthorAndBranch() throws Exception {
    commitFile("dados.txt", "valor " + term.toUpperCase(Locale.ROOT) + "\n", "feat: dados");
    String content = head();
    commitFile("arquivo-" + term + ".txt", "neutro\n", "feat: arquivo");
    String fileName = head();
    commitFile("outro.txt", "neutro\n", "fix: ajuste para " + term);
    String message = head();
    Files.writeString(repo.resolve("autor.txt"), "neutro\n");
    git("add", "autor.txt");
    run(
        List.of("git", "commit", "-q", "-m", "chore: autor"),
        Map.of("GIT_AUTHOR_NAME", "Pessoa " + term, "GIT_AUTHOR_EMAIL", "autor@example.com"));
    String author = head();
    git("branch", "tema-" + term);

    Result scan = scan();

    assertThat(scan.exitCode()).isEqualTo(1);
    assertThat(scan.output())
        .contains("HEAD: conteúdo de dados.txt")
        .contains("HEAD: nome de arquivo <nome omitido>")
        .contains("refs: nome de branch ou de tag")
        .contains("commit " + content + ": linhas adicionadas")
        .contains("commit " + fileName + ": nomes de arquivo")
        .contains("commit " + message + ": mensagem")
        .contains("commit " + author + ": autor");
    assertTermNotPrinted(scan);
  }

  @Test
  void rejectsEmptyList() throws Exception {
    Files.writeString(termsFile, "# só comentário\n\n");

    Result scan = scan();

    assertThat(scan.exitCode()).isEqualTo(2);
    assertThat(scan.output()).contains("a lista de termos está vazia");
  }

  private void assertTermNotPrinted(Result scan) {
    assertThat(scan.output().toLowerCase(Locale.ROOT))
        .doesNotContain(term.toLowerCase(Locale.ROOT));
  }

  private Result scan() throws Exception {
    return run(List.of("bash", script.toString(), termsFile.toString()), Map.of());
  }

  private void commitFile(String name, String content, String message) throws Exception {
    Files.writeString(repo.resolve(name), content);
    git("add", "--", name);
    git("commit", "-q", "-m", message);
  }

  private String head() throws Exception {
    return run(List.of("git", "rev-parse", "HEAD"), Map.of()).output().strip();
  }

  private void git(String... args) throws Exception {
    List<String> command = new ArrayList<>(List.of("git"));
    command.addAll(List.of(args));
    Result result = run(command, Map.of());
    assertThat(result.exitCode()).as(result.output()).isZero();
  }

  private Result run(List<String> command, Map<String, String> extraEnv) throws Exception {
    ProcessBuilder builder = new ProcessBuilder(command);
    builder.directory(repo.toFile());
    builder.redirectErrorStream(true);
    Map<String, String> env = builder.environment();
    env.put("GIT_CONFIG_GLOBAL", outside.resolve("gitconfig-vazio").toString());
    env.put("GIT_CONFIG_NOSYSTEM", "1");
    env.put("GIT_AUTHOR_NAME", "Teste");
    env.put("GIT_AUTHOR_EMAIL", "teste@example.com");
    env.put("GIT_COMMITTER_NAME", "Teste");
    env.put("GIT_COMMITTER_EMAIL", "teste@example.com");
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
