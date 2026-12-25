package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.CappedCommand.Result;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Roda o comando do gitleaks do ci.yml num repositório temporário. Com uma opção que o git recusa,
 * o gitleaks não lê commit nenhum e termina em sucesso; por isso cada caso confere o que ele leu.
 */
class CiGitleaksHistoryTest {

  private static final String FILE = "nota.txt";

  @TempDir Path repo;
  @TempDir Path outside;

  private HookTestRepository git;

  @BeforeEach
  void createRepository() throws Exception {
    HookTestRepository.requireOnPath("git");
    HookTestRepository.requireOnPath("gitleaks");
    git = HookTestRepository.create(repo, outside);
  }

  /** O comando do workflow, na raiz do repositório temporário. */
  private Result scan() throws Exception {
    String command =
        WorkflowFiles.runs(WorkflowFiles.load("ci.yml"), "build").stream()
            .filter(run -> run.startsWith("gitleaks git"))
            .findFirst()
            .orElseThrow();
    return git.run(List.of("bash", "-e", "-c", command));
  }

  /** Um commit feito sem os hooks, como o de quem não os instalou. */
  private void commitWithoutHooks(String text) throws Exception {
    Files.writeString(repo.resolve(FILE), text);
    assertThat(git.run(List.of("git", "add", "--", FILE)).exitCode()).isZero();
    String noHooks = "core.hooksPath=" + outside.resolve("sem-hooks");
    Result commit = git.run(List.of("git", "-c", noHooks, "commit", "-q", "-m", "sem hooks"));
    assertThat(commit.exitCode()).as(commit.output()).isZero();
  }

  private static String secret() {
    return "aws_access_key_id = " + HookTestRepository.fakeAwsKey() + "\n";
  }

  @Test
  void aSecretWrittenOnlyInTheMergeIsFound() throws Exception {
    git.conflictingMerge(FILE);
    commitWithoutHooks(secret());

    Result scan = scan();

    assertThat(scan.exitCode()).as(scan.output()).isEqualTo(1);
    assertThat(scan.output()).contains("4 commits scanned", "leaks found: 1");
  }

  /** O merge que já saiu do arquivo continua no histórico público. */
  @Test
  void aSecretRemovedAfterTheMergeIsFound() throws Exception {
    git.conflictingMerge(FILE);
    commitWithoutHooks(secret());
    commitWithoutHooks("sem segredo\n");

    Result scan = scan();

    assertThat(scan.exitCode()).as(scan.output()).isEqualTo(1);
    assertThat(scan.output()).contains("5 commits scanned", "leaks found: 1");
  }

  @Test
  void aSecretInAnotherBranchIsFound() throws Exception {
    assertThat(git.run(List.of("git", "checkout", "-q", "-b", "lado")).exitCode()).isZero();
    commitWithoutHooks(secret());
    assertThat(git.run(List.of("git", "checkout", "-q", "main")).exitCode()).isZero();

    Result scan = scan();

    assertThat(scan.exitCode()).as(scan.output()).isEqualTo(1);
    assertThat(scan.output()).contains("2 commits scanned", "leaks found: 1");
  }

  @Test
  void aMergeWithoutSecretsPassesAndIsRead() throws Exception {
    git.conflictingMerge(FILE);
    commitWithoutHooks("os dois lados\n");

    Result scan = scan();

    assertThat(scan.exitCode()).as(scan.output()).isZero();
    assertThat(scan.output()).contains("4 commits scanned", "no leaks found");
  }
}
