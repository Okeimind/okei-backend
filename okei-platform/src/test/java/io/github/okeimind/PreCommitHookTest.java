package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.CappedCommand.Result;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Exercita scripts/pre-commit.sh, instalado por scripts/install-hooks.sh, num repositório git
 * temporário com uma lista temporária de um termo gerado no teste. Precisa de git, bash e gitleaks
 * no PATH; sem o gitleaks o teste é pulado, e com CI=true ele reprova.
 */
class PreCommitHookTest {

  @TempDir Path repo;
  @TempDir Path outside;

  private HookTestRepository git;
  private String term;

  @BeforeEach
  void createRepositoryWithHook() throws Exception {
    HookTestRepository.requireOnPath("git");
    HookTestRepository.requireOnPath("gitleaks");
    git = HookTestRepository.create(repo, outside);
    term = git.term();
  }

  @Test
  void blocksCommitWithForbiddenTermInContent() throws Exception {
    Files.writeString(repo.resolve("nota.txt"), "linha com " + term.toUpperCase() + " no meio\n");

    Result commit = git.stageAndCommit("nota.txt");

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output()).contains("termo proibido no conteúdo de nota.txt");
    assertThat(git.lastCommitSubject()).isEqualTo("inicial");
  }

  @Test
  void blocksCommitWithForbiddenTermInFileName() throws Exception {
    String name = "dados-" + term + ".txt";
    Files.writeString(repo.resolve(name), "conteúdo neutro\n");

    Result commit = git.stageAndCommit(name);

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output()).contains("termo proibido no nome do arquivo");
  }

  @Test
  void blocksCommitWithForbiddenTermInAuthor() throws Exception {
    Files.writeString(repo.resolve("nota.txt"), "conteúdo neutro\n");
    assertThat(git.run(List.of("git", "add", "nota.txt")).exitCode()).isZero();

    Result commit =
        git.run(
            List.of("git", "commit", "-m", "teste"),
            Map.of("GIT_AUTHOR_NAME", "Pessoa " + term, "GIT_AUTHOR_EMAIL", "autor@example.com"));

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output()).contains("termo proibido em GIT_AUTHOR_IDENT");
  }

  @Test
  void blocksCommitWithSecretFoundByGitleaks() throws Exception {
    Files.writeString(
        repo.resolve("config.txt"),
        "aws_access_key_id = " + HookTestRepository.fakeAwsKey() + "\n");

    Result commit = git.stageAndCommit("config.txt");

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output()).contains("o gitleaks encontrou um possível segredo");
  }

  /** Com a cor forçada, o gitleaks não reconhece o diff do git. */
  @ParameterizedTest
  @ValueSource(strings = {"color.ui", "color.diff"})
  void blocksASecretWithColorForcedInTheConfiguration(String key) throws Exception {
    assertThat(git.run(List.of("git", "config", key, "always")).exitCode()).isZero();
    stageSecret("config.txt");

    assertBlockedByGitleaks(git.run(List.of("git", "commit", "-m", "teste")));
  }

  @Test
  void blocksASecretWithColorForcedInTheCommandLine() throws Exception {
    stageSecret("config.txt");

    assertBlockedByGitleaks(
        git.run(List.of("git", "-c", "color.diff=always", "commit", "-m", "teste")));
  }

  @Test
  void blocksASecretWithColorForcedInTheEnvironment() throws Exception {
    stageSecret("config.txt");

    assertBlockedByGitleaks(
        git.run(
            List.of("git", "commit", "-m", "teste"),
            Map.of(
                "GIT_CONFIG_COUNT", "1",
                "GIT_CONFIG_KEY_0", "color.diff",
                "GIT_CONFIG_VALUE_0", "always")));
  }

  /** Sem a versão anterior do arquivo, o git diff falha, e o gitleaks sozinho sairia com 0. */
  @Test
  void blocksTheCommitWhenGitCannotReadTheStage() throws Exception {
    git.loseObject("HEAD:README.md");
    stageSecret("README.md");

    Result commit = git.run(List.of("git", "commit", "-m", "teste"));

    assertThat(commit.exitCode()).as(commit.output()).isNotZero();
    assertThat(commit.output()).contains("não conseguiu ler o stage inteiro");
  }

  private void stageSecret(String file) throws Exception {
    Files.writeString(
        repo.resolve(file), "aws_access_key_id = " + HookTestRepository.fakeAwsKey() + "\n");
    assertThat(git.run(List.of("git", "add", "--", file)).exitCode()).isZero();
  }

  private void assertBlockedByGitleaks(Result commit) throws Exception {
    assertThat(commit.exitCode()).as(commit.output()).isNotZero();
    assertThat(commit.output()).contains("o gitleaks encontrou um possível segredo");
    assertThat(git.lastCommitSubject()).isEqualTo("inicial");
  }

  @Test
  void blocksAForbiddenTermInALinkThatBecameAFile() throws Exception {
    Files.createSymbolicLink(repo.resolve("nota.txt"), Path.of("README.md"));
    assertThat(git.stageAndCommit("nota.txt").exitCode()).isZero();
    Files.delete(repo.resolve("nota.txt"));
    Files.writeString(repo.resolve("nota.txt"), "linha com " + term + "\n");

    Result commit = git.stageAndCommit("nota.txt");

    assertThat(commit.exitCode()).as(commit.output()).isNotZero();
    assertThat(commit.output()).contains("termo proibido no conteúdo de nota.txt");
  }

  /** O stage de um merge traz a resolução do conflito, que não está em nenhum dos dois lados. */
  @Test
  void blocksTheMergeWhoseConflictWasResolvedWithASecret() throws Exception {
    git.conflictingMerge("nota.txt");
    Files.writeString(
        repo.resolve("nota.txt"), "aws_access_key_id = " + HookTestRepository.fakeAwsKey() + "\n");

    Result commit = git.stageAndCommit("nota.txt");

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output()).contains("o gitleaks encontrou um possível segredo");
    assertThat(git.lastCommitSubject()).isEqualTo("principal");
  }

  @Test
  void blocksTheMergeWhoseConflictWasResolvedWithAForbiddenTerm() throws Exception {
    git.conflictingMerge("nota.txt");
    Files.writeString(repo.resolve("nota.txt"), "linha com " + term + "\n");

    Result commit = git.stageAndCommit("nota.txt");

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output()).contains("termo proibido no conteúdo de nota.txt");
  }

  @Test
  void allowsCleanCommit() throws Exception {
    Files.writeString(repo.resolve("nota.txt"), "conteúdo neutro\n");

    Result commit = git.stageAndCommit("nota.txt");

    assertThat(commit.exitCode()).as(commit.output()).isZero();
    assertThat(git.lastCommitSubject()).isEqualTo("teste");
  }

  @Test
  void failsWithoutTermsList() throws Exception {
    Files.writeString(repo.resolve("nota.txt"), "conteúdo neutro\n");
    assertThat(git.run(List.of("git", "add", "nota.txt")).exitCode()).isZero();

    Result commit =
        git.run(List.of("git", "commit", "-m", "teste"), Map.of("OKEI_FORBIDDEN_TERMS_FILE", ""));

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output()).contains("defina OKEI_FORBIDDEN_TERMS_FILE");
  }
}
