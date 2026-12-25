package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.abort;

import io.github.okeimind.CappedCommand.Result;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Repositório git temporário com os hooks de scripts/install-hooks.sh e uma lista temporária de um
 * termo gerado no teste. O git roda sem a configuração global e de sistema da máquina.
 */
final class HookTestRepository {

  private static final List<String> GIT_COMMIT = List.of("git", "commit");

  private final Path repo;
  private final Path outside;
  private final String term;
  private final Path termsFile;
  private boolean hooksInstalled;

  private HookTestRepository(Path repo, Path outside) throws IOException {
    this.repo = repo;
    this.outside = outside;
    this.term = "isca" + UUID.randomUUID().toString().replace("-", "");
    this.termsFile = outside.resolve("termos.txt");
    Files.writeString(termsFile, "# lista de teste\n\n" + term + "\n", StandardCharsets.UTF_8);
  }

  /** Cria o repositório em {@code repo}, com um commit inicial, e instala os hooks. */
  static HookTestRepository create(Path repo, Path outside) throws Exception {
    HookTestRepository repository = new HookTestRepository(repo, outside);
    assertThat(repository.run(List.of("git", "init", "-q", "-b", "main")).exitCode()).isZero();
    Files.writeString(repo.resolve("README.md"), "teste\n");
    assertThat(repository.run(List.of("git", "add", "README.md")).exitCode()).isZero();
    assertThat(repository.run(List.of("git", "commit", "-q", "-m", "inicial")).exitCode()).isZero();

    Result install =
        repository.run(List.of("bash", scripts().resolve("install-hooks.sh").toString()));
    assertThat(install.exitCode()).as(install.output()).isZero();
    repository.hooksInstalled = true;
    return repository;
  }

  static Path scripts() {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    return module.toAbsolutePath().getParent().resolve("scripts");
  }

  /**
   * Pula o teste sem o executável no PATH. No CI, que instala todos antes do build, a falta dele
   * reprova: uma classe inteira pulada terminaria verde.
   */
  static void requireOnPath(String executable) {
    requireOnPath(executable, Boolean.parseBoolean(System.getenv("CI")));
  }

  static void requireOnPath(String executable, boolean ci) {
    if (onPath(executable)) {
      return;
    }
    String reason = executable + " não está no PATH";
    if (ci) {
      fail(reason + ", e no CI o teste não pode ser pulado");
    }
    abort(reason);
  }

  static boolean onPath(String executable) {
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

  Path dir() {
    return repo;
  }

  Path outside() {
    return outside;
  }

  String term() {
    return term;
  }

  Path termsFile() {
    return termsFile;
  }

  Result stageAndCommit(String file) throws Exception {
    assertThat(run(List.of("git", "add", "--", file)).exitCode()).isZero();
    return run(List.of("git", "commit", "-m", "teste"));
  }

  /**
   * Deixa o repositório no meio de um merge com conflito em {@code file}: cada lado escreveu a sua
   * versão, com os commits "lado" e "principal", e falta resolver.
   */
  void conflictingMerge(String file) throws Exception {
    assertThat(run(List.of("git", "checkout", "-q", "-b", "lado")).exitCode()).isZero();
    writeAndCommit(file, "lado");
    assertThat(run(List.of("git", "checkout", "-q", "main")).exitCode()).isZero();
    writeAndCommit(file, "principal");
    Result merge = run(List.of("git", "merge", "lado"));
    assertThat(merge.exitCode()).as(merge.output()).isNotZero();
    assertThat(repo.resolve(".git/MERGE_HEAD")).exists();
  }

  /** Apaga do repositório o conteúdo de {@code revision}, como um objeto perdido ou corrompido. */
  void loseObject(String revision) throws Exception {
    Result object = run(List.of("git", "rev-parse", "--verify", revision));
    assertThat(object.exitCode()).as(object.output()).isZero();
    String hash = object.output().strip();
    Files.delete(repo.resolve(".git/objects/" + hash.substring(0, 2) + "/" + hash.substring(2)));
  }

  private void writeAndCommit(String file, String text) throws Exception {
    Files.writeString(repo.resolve(file), text + "\n");
    assertThat(run(List.of("git", "add", "--", file)).exitCode()).isZero();
    Result commit = run(List.of("git", "commit", "-q", "-m", text));
    assertThat(commit.exitCode()).as(commit.output()).isZero();
  }

  /**
   * Chave no formato de um access key id da AWS, sorteada a cada execução. Os 16 caracteres não se
   * repetem, porque o gitleaks ignora a chave de pouca variedade.
   */
  static String fakeAwsKey() {
    List<String> alphabet = new ArrayList<>(List.of("ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".split("")));
    Collections.shuffle(alphabet, new SecureRandom());
    return "AK" + "IA" + String.join("", alphabet.subList(0, 16));
  }

  String lastCommitSubject() throws Exception {
    return run(List.of("git", "log", "-1", "--format=%s")).output().strip();
  }

  Result run(List<String> command) throws Exception {
    return run(command, Map.of());
  }

  Result run(List<String> command, Map<String, String> extraEnv) throws Exception {
    return run(command, extraEnv, Set.of());
  }

  /**
   * Como {@link #run(List, Map)}, sem as variáveis de {@code removedEnv}, como o autor. Com os
   * hooks instalados, todo git commit passa pelo pre-commit, que precisa do gitleaks.
   */
  Result run(List<String> command, Map<String, String> extraEnv, Set<String> removedEnv)
      throws Exception {
    return run(command, extraEnv, removedEnv, CappedCommand.CEILING);
  }

  /** Como {@link #run(List, Map, Set)}, com o teto de tempo de relógio do teste. */
  Result run(
      List<String> command, Map<String, String> extraEnv, Set<String> removedEnv, Duration ceiling)
      throws Exception {
    if (hooksInstalled && command.size() > 1 && command.subList(0, 2).equals(GIT_COMMIT)) {
      requireOnPath("gitleaks");
    }
    ProcessBuilder builder = new ProcessBuilder(command);
    builder.directory(repo.toFile());
    Map<String, String> env = builder.environment();
    env.put("GIT_CONFIG_GLOBAL", outside.resolve("gitconfig-vazio").toString());
    env.put("GIT_CONFIG_NOSYSTEM", "1");
    env.put("GIT_AUTHOR_NAME", "Teste");
    env.put("GIT_AUTHOR_EMAIL", "teste@example.com");
    env.put("GIT_COMMITTER_NAME", "Teste");
    env.put("GIT_COMMITTER_EMAIL", "teste@example.com");
    env.put("OKEI_FORBIDDEN_TERMS_FILE", termsFile.toString());
    env.putAll(extraEnv);
    env.keySet().removeAll(removedEnv);

    return CappedCommand.run(builder, ceiling);
  }
}
