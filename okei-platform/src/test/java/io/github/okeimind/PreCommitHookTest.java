package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.okeimind.HookTestRepository.Result;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Exercita scripts/pre-commit.sh, instalado por scripts/install-hooks.sh, num repositório git
 * temporário com uma lista temporária de um termo gerado no teste. Precisa de git, bash e gitleaks
 * no PATH; sem o gitleaks o teste é pulado (o CI instala o gitleaks antes do build).
 */
class PreCommitHookTest {

  @TempDir Path repo;
  @TempDir Path outside;

  private HookTestRepository git;
  private String term;

  @BeforeEach
  void createRepositoryWithHook() throws Exception {
    assumeTrue(HookTestRepository.onPath("git"), "git não está no PATH");
    assumeTrue(HookTestRepository.onPath("gitleaks"), "gitleaks não está no PATH");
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
    Files.writeString(repo.resolve("config.txt"), "aws_access_key_id = " + fakeAwsKey() + "\n");

    Result commit = git.stageAndCommit("config.txt");

    assertThat(commit.exitCode()).isNotZero();
    assertThat(commit.output()).contains("o gitleaks encontrou um possível segredo");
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
}
