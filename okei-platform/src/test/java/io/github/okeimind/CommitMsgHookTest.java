package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.okeimind.HookTestRepository.Result;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Exercita scripts/commit-msg.sh, instalado por scripts/install-hooks.sh junto com o pre-commit,
 * num repositório git temporário. Os casos de commit passam pelo pre-commit antes, então o teste
 * precisa de git, bash e gitleaks no PATH; sem o gitleaks ele é pulado, como o {@link
 * PreCommitHookTest}.
 */
class CommitMsgHookTest {

  @TempDir Path repo;
  @TempDir Path outside;

  private HookTestRepository git;
  private String term;

  @BeforeEach
  void createRepositoryWithHooks() throws Exception {
    assumeTrue(HookTestRepository.onPath("git"), "git não está no PATH");
    assumeTrue(HookTestRepository.onPath("gitleaks"), "gitleaks não está no PATH");
    git = HookTestRepository.create(repo, outside);
    term = git.term();
    Files.writeString(repo.resolve("nota.txt"), "conteúdo neutro\n");
    assertThat(git.run(List.of("git", "add", "nota.txt")).exitCode()).isZero();
  }

  @Test
  void installsTheHookNextToThePreCommit() throws Exception {
    Path hooks = repo.resolve(".git/hooks");

    assertThat(hooks.resolve("commit-msg")).isSymbolicLink();
    assertThat(Files.readSymbolicLink(hooks.resolve("commit-msg")))
        .isEqualTo(HookTestRepository.scripts().resolve("commit-msg.sh"));
    assertThat(hooks.resolve("pre-commit")).isSymbolicLink();
  }

  @Test
  void blocksMessageWithForbiddenTermAndShowsOnlyTheFieldAndTheCount() throws Exception {
    String subject = "feat: incluir " + term.toUpperCase() + " no assunto";

    Result commit = commit(subject, "corpo neutro", "outra linha com " + term);

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output())
        .contains("commit-msg: termo proibido na mensagem (2 linha(s) com ocorrência)")
        .contains("commit-msg: commit bloqueado.")
        .doesNotContainIgnoringCase(term)
        .doesNotContain("no assunto")
        .doesNotContain("outra linha");
    assertThat(git.lastCommitSubject()).isEqualTo("inicial");
  }

  @Test
  void allowsMessageWithoutForbiddenTerm() throws Exception {
    Result commit = commit("feat: incluir nota", "corpo neutro");

    assertThat(commit.exitCode()).as(commit.output()).isZero();
    assertThat(git.lastCommitSubject()).isEqualTo("feat: incluir nota");
  }

  @Test
  void ignoresTheDiffBelowTheScissorsLineOfVerboseCommits() throws Exception {
    Path message = outside.resolve("mensagem.txt");
    Files.writeString(
        message,
        "feat: incluir nota\n\n"
            + "# ------------------------ >8 ------------------------\n"
            + "+linha do diff com "
            + term
            + "\n",
        StandardCharsets.UTF_8);

    Result hook = runHook(message, Map.of());

    assertThat(hook.exitCode()).as(hook.output()).isZero();
  }

  @Test
  void refusesWithoutTheVariable() throws Exception {
    Result hook = runHook(neutralMessage(), Map.of("OKEI_FORBIDDEN_TERMS_FILE", ""));

    assertThat(hook.exitCode()).isNotZero();
    assertThat(hook.output()).contains("commit-msg: defina OKEI_FORBIDDEN_TERMS_FILE");
  }

  @Test
  void refusesWithoutTheList() throws Exception {
    Map<String, String> missing =
        Map.of("OKEI_FORBIDDEN_TERMS_FILE", outside.resolve("ausente.txt").toString());

    Result hook = runHook(neutralMessage(), missing);

    assertThat(hook.exitCode()).isNotZero();
    assertThat(hook.output()).contains("commit-msg: não foi possível ler a lista");
  }

  @Test
  void refusesWithAnEmptyList() throws Exception {
    Path empty = outside.resolve("vazia.txt");
    Files.writeString(empty, "# só comentário\n\n");

    Result hook = runHook(neutralMessage(), Map.of("OKEI_FORBIDDEN_TERMS_FILE", empty.toString()));

    assertThat(hook.exitCode()).isNotZero();
    assertThat(hook.output()).contains("commit-msg: a lista apontada por");
  }

  private Result commit(String subject, String... body) throws Exception {
    Path message = outside.resolve("mensagem.txt");
    Files.writeString(
        message, subject + "\n\n" + String.join("\n", body) + "\n", StandardCharsets.UTF_8);
    return git.run(List.of("git", "commit", "-F", message.toString()));
  }

  private Path neutralMessage() throws Exception {
    Path message = outside.resolve("mensagem.txt");
    Files.writeString(message, "feat: incluir nota\n", StandardCharsets.UTF_8);
    return message;
  }

  /** Roda o hook instalado direto, como o git o chama, sem passar pelo pre-commit. */
  private Result runHook(Path message, Map<String, String> env) throws Exception {
    return git.run(List.of("bash", ".git/hooks/commit-msg", message.toString()), env);
  }
}
