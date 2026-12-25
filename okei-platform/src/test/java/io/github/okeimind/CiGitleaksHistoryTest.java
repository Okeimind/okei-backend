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
 * Roda o passo do gitleaks do ci.yml num repositório temporário. Cada caso confere quantos commits
 * o gitleaks leu, porque ele termina em sucesso mesmo sem ler nenhum.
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

  /** O passo do workflow, na raiz do repositório temporário. */
  private Result scan() throws Exception {
    String command =
        WorkflowFiles.runs(WorkflowFiles.load("ci.yml"), "build").stream()
            .filter(run -> run.contains("gitleaks git"))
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

  /** O link que vira arquivo não é um arquivo novo nem um modificado para o git. */
  @Test
  void aSecretInALinkThatBecameAFileIsFound() throws Exception {
    Files.createSymbolicLink(repo.resolve(FILE), Path.of("README.md"));
    assertThat(git.stageAndCommit(FILE).exitCode()).isZero();
    Files.delete(repo.resolve(FILE));
    commitWithoutHooks(secret());

    Result scan = scan();

    assertThat(scan.exitCode()).as(scan.output()).isEqualTo(1);
    assertThat(scan.output()).contains("3 commits scanned", "leaks found: 1");
  }

  /** Com o atributo, o diff do git diz só que o arquivo é binário e mudou. */
  @Test
  void aSecretInAFileMarkedAsBinaryIsFound() throws Exception {
    Files.writeString(repo.resolve(".gitattributes"), "*.txt -diff\n");
    assertThat(git.stageAndCommit(".gitattributes").exitCode()).isZero();
    commitWithoutHooks(secret());

    Result scan = scan();

    assertThat(scan.exitCode()).as(scan.output()).isEqualTo(1);
    assertThat(scan.output()).contains("3 commits scanned", "leaks found: 1");
  }

  /** O git log para no commit mais novo, antes do segredo, e o gitleaks sozinho sairia com 0. */
  @Test
  void aGitLogThatFailsStopsTheStep() throws Exception {
    commitWithoutHooks(secret());
    commitWithoutHooks("sem segredo\n");
    git.loseObject("HEAD:" + FILE);

    Result scan = scan();

    assertThat(scan.exitCode()).as(scan.output()).isNotZero();
    assertThat(scan.output()).doesNotContain("commits scanned");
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
