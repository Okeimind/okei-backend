package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.abort;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Repositório git temporário com os hooks de scripts/install-hooks.sh e uma lista temporária de um
 * termo gerado no teste. O git roda sem a configuração global e de sistema da máquina.
 */
final class HookTestRepository {

  record Result(int exitCode, String output) {}

  private static final List<String> GIT_COMMIT = List.of("git", "commit");

  /** Tempo de relógio em que um comando parado é encerrado, com os filhos, e reprova o teste. */
  private static final Duration CEILING = Duration.ofSeconds(60);

  /** Espera pelo fim dos processos já encerrados. */
  private static final Duration CLEANUP = Duration.ofSeconds(10);

  /**
   * Roda o comando num grupo de processos próprio e lidera esse grupo. Um filho deixado por um hook
   * que já terminou perde o pai, mas continua no grupo.
   *
   * <p>O líder fecha a saída quando o comando termina e só sai quando o teste fecha a entrada dele.
   * Enquanto ele vive, o sistema não dá o número do grupo a outro processo.
   */
  private static final String LEADER =
      """
      setpgrp(0, 0);
      my $pid = fork() // die "fork: $!\\n";
      if ($pid == 0) { exec { $ARGV[0] } @ARGV or die "$ARGV[0]: $!\\n" }
      waitpid($pid, 0);
      my $code = $? & 127 ? 128 + ($? & 127) : $? >> 8;
      close(STDOUT);
      close(STDERR);
      sysread(STDIN, my $end, 1);
      exit($code);
      """;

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
    return run(command, extraEnv, removedEnv, CEILING);
  }

  /** Como {@link #run(List, Map, Set)}, com o teto de tempo de relógio do teste. */
  Result run(
      List<String> command, Map<String, String> extraEnv, Set<String> removedEnv, Duration ceiling)
      throws Exception {
    if (hooksInstalled && command.size() > 1 && command.subList(0, 2).equals(GIT_COMMIT)) {
      requireOnPath("gitleaks");
    }
    List<String> led = new ArrayList<>(List.of("perl", "-e", LEADER, "--"));
    led.addAll(command);
    ProcessBuilder builder = new ProcessBuilder(led);
    builder.directory(repo.toFile());
    builder.redirectErrorStream(true);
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

    Process leader = builder.start();
    // A leitura só termina quando o último processo com a saída aberta sai, então fica em outra
    // thread, e o teto conta desde o início
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    Thread reader = Thread.ofVirtual().start(() -> copy(leader, output));
    if (!reader.join(ceiling)) {
      killGroup(leader);
      reader.join(CLEANUP);
      fail(
          "O teto de %d s encerrou o comando e os filhos dele: %s%nSaída até o teto:%n%s"
              .formatted(ceiling.toSeconds(), command, output.toString(StandardCharsets.UTF_8)));
    }
    leader.getOutputStream().close();
    if (!leader.waitFor(CLEANUP.toSeconds(), TimeUnit.SECONDS)) {
      killGroup(leader);
      fail("O comando fechou a saída e não terminou: " + command);
    }
    return new Result(leader.exitValue(), output.toString(StandardCharsets.UTF_8));
  }

  private static void copy(Process process, ByteArrayOutputStream output) {
    try (InputStream input = process.getInputStream()) {
      input.transferTo(output);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Encerra o grupo pelo número do líder, que ainda está vivo e foi iniciado por este teste. */
  private static void killGroup(Process leader) throws Exception {
    if (leader.isAlive()) {
      new ProcessBuilder("bash", "-c", "kill -KILL -- \"-$1\"", "teto", Long.toString(leader.pid()))
          .redirectErrorStream(true)
          .redirectOutput(ProcessBuilder.Redirect.DISCARD)
          .start()
          .waitFor(CLEANUP.toSeconds(), TimeUnit.SECONDS);
    }
    // Se o líder ainda nem criou o grupo, o kill acima não acha ninguém
    leader.destroyForcibly();
  }
}
