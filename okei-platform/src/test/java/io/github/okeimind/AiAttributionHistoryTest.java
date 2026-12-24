package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.okeimind.HookTestRepository.Result;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Exercita o modo --history de scripts/check-ai-attribution.sh, o que o workflow de termos roda no
 * CI, sobre mensagens, autores, committers e tags anotadas, num repositório git temporário sem
 * hooks. Os commits-isca são gravados com git commit-tree, que não passa por hook, como um commit
 * que chegasse de fora. Precisa de git e bash no PATH.
 */
class AiAttributionHistoryTest {

  private static final List<String> SCAN = List.of("bash", script().toString(), "--history");

  private static final String NEUTRAL = "feat: nota\n\nCorpo neutro.\n";

  private static final int AUTHOR_WORDS = 250_000;
  private static final int MESSAGE_WORDS = 320_000;
  private static final int SPACES = 1_000_000;

  @TempDir Path repo;
  @TempDir Path outside;

  @BeforeEach
  void createRepository() throws Exception {
    assumeTrue(HookTestRepository.onPath("git"), "git não está no PATH");
    assertThat(git("init", "-q", "-b", "main").exitCode()).isZero();
    Files.writeString(repo.resolve("README.md"), "teste\n");
    assertThat(git("add", "README.md").exitCode()).isZero();
    assertThat(git("commit", "-q", "-m", "docs: inicial", "-m", "Corpo neutro.").exitCode())
        .isZero();
  }

  @Test
  void passesWhenNoMessageHasAttribution() throws Exception {
    commitTree(
        "main",
        "feat: validar o IAM via proxy\n\nCo-authored-by: Ana <ia.silva@example.com>\n",
        Map.of(
            "GIT_AUTHOR_NAME", "Ana",
            "GIT_AUTHOR_EMAIL", "ia.silva@example.com",
            "GIT_COMMITTER_NAME", "GitHub",
            "GIT_COMMITTER_EMAIL", "noreply@github.com"));
    assertThat(git("tag", "-a", "v0.1.0", "-m", "Versão 0.1.0", "-m", "Corpo neutro.").exitCode())
        .isZero();

    Result scan = scan();

    assertThat(scan.exitCode()).as(scan.output()).isZero();
    assertThat(scan.output())
        .contains("2 commit(s) e 1 tag(s) anotada(s) verificados")
        .contains("Nenhuma atribuição a IA no histórico.");
  }

  @Test
  void findsAttributionInAnyRefAndShowsOnlyTheCommitAndTheRule() throws Exception {
    String bait = "Co-Authored-By: Claude <noreply@anthropic.com>";
    String onBranch = commitTree("isca", "feat: nota\n\nCorpo neutro.\n\n" + bait + "\n");
    String onMain =
        commitTree(
            "main",
            "fix: nota\n\nMensagem gerada por Claude.\n\n"
                + "Assisted-by: Claude Code:claude-opus\nSigned-off-by: Claude\n");

    Result scan = scan();

    assertThat(scan.exitCode()).isEqualTo(1);
    assertThat(scan.output())
        .contains("commit " + onBranch + ": trailer de IA (1 linha(s))")
        .contains("commit " + onBranch + ": link de IA (1 linha(s))")
        .contains("commit " + onMain + ": trailer de IA (2 linha(s))")
        .contains("commit " + onMain + ": frase de autoria de IA (1 linha(s))")
        .contains("3 commit(s) e 0 tag(s) anotada(s) verificados")
        .contains("Atribuição a IA encontrada no histórico.")
        .doesNotContain(bait)
        .doesNotContain("claude-opus");
  }

  @Test
  void findsAuthorCommitterAndAnnotatedTagFromAnAiTool() throws Exception {
    String byAuthor =
        commitTree(
            "autor",
            "feat: nota\n\nCorpo neutro.\n",
            Map.of("GIT_AUTHOR_NAME", "Claude", "GIT_AUTHOR_EMAIL", "noreply@anthropic.com"));
    String byCommitter =
        commitTree(
            "committer",
            "feat: nota\n\nCorpo neutro.\n",
            Map.of(
                "GIT_COMMITTER_NAME", "copilot-swe-agent[bot]",
                "GIT_COMMITTER_EMAIL", "bot@example.com"));
    assertThat(
            run(
                    List.of("git", "tag", "-a", "isca", "-m", "Versão", "-m", "Gerado pelo Claude"),
                    Map.of("GIT_COMMITTER_EMAIL", "bot@openai.com"))
                .exitCode())
        .isZero();
    assertThat(git("tag", "leve").exitCode()).isZero();
    String tag = git("rev-parse", "refs/tags/isca").output().strip();

    Result scan = scan();

    assertThat(scan.exitCode()).isEqualTo(1);
    assertThat(scan.output())
        .contains("commit " + byAuthor + ": autor, nome ou e-mail de IA")
        .doesNotContain("commit " + byAuthor + ": committer")
        .contains("commit " + byCommitter + ": committer, nome ou e-mail de IA")
        .doesNotContain("commit " + byCommitter + ": autor")
        .contains("tag " + tag + ": frase de autoria de IA (1 linha(s))")
        .contains("tag " + tag + ": tagger, nome ou e-mail de IA")
        .contains("3 commit(s) e 1 tag(s) anotada(s) verificados")
        .doesNotContain("anthropic")
        .doesNotContain("Gerado pelo");
  }

  /**
   * Um autor de 500 KB e uma mensagem de 640 KB entram só sem hook, e o --history precisa acusar os
   * dois pelo tamanho, sem analisar o conteúdo. A CPU não pode crescer além do linear em relação a
   * um autor e uma mensagem oito vezes menores, também acima do limite.
   */
  @Test
  void reportsOversizedAuthorAndMessageWithoutAnalyzingThem() throws Exception {
    assertThat(MESSAGE_WORDS / CpuGrowth.SCALE * 2).isGreaterThan(64 * 1024);
    String smallAuthor =
        hashCommit("autor-grande", "a ".repeat(AUTHOR_WORDS / CpuGrowth.SCALE) + "a", NEUTRAL);
    String smallMessage =
        commitTree(
            "mensagem-grande",
            "feat: nota\n\n" + "o ".repeat(MESSAGE_WORDS / CpuGrowth.SCALE) + "\n");
    String byAuthor = hashCommit("autor-grande", "a ".repeat(AUTHOR_WORDS) + "a", NEUTRAL);
    String byMessage =
        commitTree("mensagem-grande", "feat: nota\n\n" + "o ".repeat(MESSAGE_WORDS) + "\n");

    Result scan =
        scanGrowsLinearlyUnderLoad(
            Map.of("autor-grande", smallAuthor, "mensagem-grande", smallMessage),
            Map.of("autor-grande", byAuthor, "mensagem-grande", byMessage));

    assertThat(scan.exitCode()).isEqualTo(1);
    assertThat(scan.output())
        .contains("commit " + byAuthor + ": autor, nome ou e-mail com mais de 256 caracteres")
        .contains("commit " + byMessage + ": mensagem com mais de 64 KiB, não analisada");
  }

  /**
   * Um autor com 1 milhão de espaços no meio, montado com git hash-object como faria quem pula os
   * hooks. O --history precisa acusá-lo pelo tamanho antes de aparar o nome, o que com alternância
   * teria custo quadrático nos espaços.
   */
  @Test
  void reportsAnAuthorOfOneMegabyteOfSpacesInLinearCpu() throws Exception {
    String small = hashCommit("espacos", "x" + " ".repeat(SPACES / CpuGrowth.SCALE) + "x", NEUTRAL);
    String large = hashCommit("espacos", "x" + " ".repeat(SPACES) + "x", NEUTRAL);

    Result scan = scanGrowsLinearlyUnderLoad(Map.of("espacos", small), Map.of("espacos", large));

    assertThat(scan.exitCode()).isEqualTo(1);
    assertThat(scan.output())
        .contains("commit " + large + ": autor, nome ou e-mail com mais de 256 caracteres");
  }

  /**
   * Mede a CPU do --history com os branches nos commits pequenos e nos grandes, com todos os
   * processadores ocupados, confere que ela não cresce além do linear e devolve a última varredura
   * dos grandes.
   */
  private Result scanGrowsLinearlyUnderLoad(Map<String, String> small, Map<String, String> large)
      throws Exception {
    AtomicReference<Result> last = new AtomicReference<>();
    CpuGrowth growth;
    try (CpuGrowth.Load load = new CpuGrowth.Load()) {
      growth =
          CpuGrowth.measure(
              outside.resolve("cpu.txt"),
              wrapper -> {
                Result scan = scanOf(small, wrapper);
                assertThat(scan.exitCode()).as(scan.output()).isEqualTo(1);
              },
              wrapper -> last.set(scanOf(large, wrapper)));
    }
    assertThat(growth.linear())
        .as("a CPU cresceu mais de %d vezes: %s", CpuGrowth.LIMIT, growth)
        .isTrue();
    return last.get();
  }

  private Result scanOf(Map<String, String> branches, List<String> wrapper) throws Exception {
    for (Map.Entry<String, String> branch : branches.entrySet()) {
      assertThat(git("update-ref", "refs/heads/" + branch.getKey(), branch.getValue()).exitCode())
          .isZero();
    }
    return run(CpuGrowth.join(wrapper, SCAN));
  }

  @Test
  void refusesWithoutArguments() throws Exception {
    Result scan = run(List.of("bash", script().toString()));

    assertThat(scan.exitCode()).isEqualTo(2);
    assertThat(scan.output()).contains("uso:");
  }

  /** Grava um commit filho da ponta de {@code ref} sem passar por hook e move o ref para ele. */
  private String commitTree(String ref, String message) throws Exception {
    return commitTree(ref, message, Map.of());
  }

  /** Como {@link #commitTree(String, String)}, com autor ou committer trocados por {@code env}. */
  private String commitTree(String ref, String message, Map<String, String> env) throws Exception {
    Path file = outside.resolve("mensagem.txt");
    Files.writeString(file, message, StandardCharsets.UTF_8);
    String sha =
        run(List.of("git", "commit-tree", "main^{tree}", "-p", "main", "-F", file.toString()), env)
            .output()
            .strip();
    assertThat(sha).matches("[0-9a-f]{40}");
    assertThat(git("update-ref", "refs/heads/" + ref, sha).exitCode()).isZero();
    return sha;
  }

  /**
   * Grava, com git hash-object e sem passar por hook, um commit filho da ponta de main com o nome
   * de autor dado, e move {@code ref} para ele. O objeto vai por arquivo, porque um nome grande não
   * cabe em argumento nem em variável de ambiente no Linux.
   */
  private String hashCommit(String ref, String authorName, String message) throws Exception {
    String tree = git("rev-parse", "main^{tree}").output().strip();
    String parent = git("rev-parse", "main").output().strip();
    String object =
        "tree "
            + tree
            + "\nparent "
            + parent
            + "\nauthor "
            + authorName
            + " <a@example.com> 1700000000 +0000\n"
            + "committer Teste <teste@example.com> 1700000000 +0000\n\n"
            + message;
    Path file = outside.resolve("objeto.txt");
    Files.writeString(file, object, StandardCharsets.UTF_8);
    String sha = git("hash-object", "-t", "commit", "-w", file.toString()).output().strip();
    assertThat(sha).matches("[0-9a-f]{40}");
    assertThat(git("update-ref", "refs/heads/" + ref, sha).exitCode()).isZero();
    return sha;
  }

  private Result scan() throws Exception {
    return run(SCAN);
  }

  private static Path script() {
    return HookTestRepository.scripts().resolve("check-ai-attribution.sh");
  }

  private Result git(String... args) throws Exception {
    List<String> command = new ArrayList<>(List.of("git"));
    command.addAll(List.of(args));
    return run(command);
  }

  private Result run(List<String> command) throws Exception {
    return run(command, Map.of());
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
      throw new IllegalStateException("Comando não terminou: " + command);
    }
    return new Result(process.exitValue(), output);
  }
}
