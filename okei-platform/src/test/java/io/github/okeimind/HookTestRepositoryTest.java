package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.opentest4j.AssertionFailedError;
import org.opentest4j.TestAbortedException;

/**
 * O que acontece com os testes dos hooks sem um executável de que eles precisam e com um hook que
 * não termina.
 */
class HookTestRepositoryTest {

  private static final String MISSING = "okei-executavel-ausente";
  private static final Duration CEILING = Duration.ofSeconds(5);

  @TempDir Path repo;
  @TempDir Path outside;

  @Test
  void aMissingExecutableFailsInCi() {
    assertThatThrownBy(() -> HookTestRepository.requireOnPath(MISSING, true))
        .isInstanceOf(AssertionFailedError.class)
        .hasMessageContaining(MISSING + " não está no PATH");
  }

  @Test
  void aMissingExecutableSkipsOutsideCi() {
    assertThatThrownBy(() -> HookTestRepository.requireOnPath(MISSING, false))
        .isInstanceOf(TestAbortedException.class)
        .hasMessageContaining(MISSING + " não está no PATH");
  }

  @Test
  void anExecutableOnThePathIsAccepted() {
    assertThatCode(() -> HookTestRepository.requireOnPath("bash", true)).doesNotThrowAnyException();
  }

  /** Um hook parado não gasta CPU, então o limite de CPU da medida não o encerra. */
  @Test
  void aSleepingHookIsEndedAtTheCeiling() throws Exception {
    Path pids = outside.resolve("pids");

    assertEndedAtTheCeiling(
        """
        echo "antes de parar"
        sleep 300 &
        echo "$$ $!" >"%s"
        wait
        """
            .formatted(pids),
        "antes de parar");

    assertThat(alive(pids)).isEmpty();
  }

  /** O hook e o git terminam, e o filho que ficou sem pai mantém a saída aberta. */
  @Test
  void aChildHoldingTheOutputOfAFinishedHookIsEndedAtTheCeiling() throws Exception {
    Path pids = outside.resolve("pids");

    HookTestRepository git =
        assertEndedAtTheCeiling(
            """
            sleep 300 &
            echo "$!" >"%s"
            echo "hook terminado"
            exit 0
            """
                .formatted(pids),
            "hook terminado");

    assertThat(alive(pids)).isEmpty();
    assertThat(git.lastCommitSubject()).isEqualTo("teste do teto");
  }

  @Test
  void theExitCodeAndTheOutputOfTheCommandAreKept() throws Exception {
    HookTestRepository git = HookTestRepository.create(repo, outside);

    assertThat(git.run(List.of("bash", "-c", "echo saída; echo erro >&2; exit 7")))
        .isEqualTo(new CappedCommand.Result(7, "saída\nerro\n"));
    assertThat(git.run(List.of("bash", "-c", "kill -TERM $$")).exitCode()).isEqualTo(128 + 15);
  }

  /** Um teste que só espera código diferente de zero não pode passar sem o comando. */
  @Test
  void aCommandThatDoesNotStartIsAnException() {
    assertThatThrownBy(() -> CappedCommand.run(new ProcessBuilder(MISSING, "argumento")))
        .isInstanceOf(IOException.class)
        .hasMessageStartingWith(
            "O comando não começou: [" + MISSING + ", argumento]: No such file");
  }

  @Test
  void aWarningBeforeTheFailureToStartDoesNotHideIt() throws Exception {
    Files.writeString(outside.resolve("Aviso.pm"), "print STDERR qq(aviso\\n);\n1;\n");
    ProcessBuilder builder = new ProcessBuilder(MISSING, "argumento");
    builder.environment().put("PERL5LIB", outside.toString());
    builder.environment().put("PERL5OPT", "-MAviso");

    assertThatThrownBy(() -> CappedCommand.run(builder))
        .isInstanceOf(IOException.class)
        .hasMessageStartingWith(
            "O comando não começou: [" + MISSING + ", argumento]: No such file");
  }

  /** O ps mostra os argumentos do líder, e a marca do comando que não começou é um deles. */
  @Test
  void aCommandThatListsTheLeaderIsNotAFailureToStart() throws Exception {
    CappedCommand.Result listed =
        CappedCommand.run(new ProcessBuilder("sh", "-c", "ps -ww -o command= -p $PPID"));

    assertThat(listed.exitCode()).isZero();
    assertThat(listed.output()).contains("setpgrp");
  }

  @Test
  void aMissingLocaleDoesNotEnterTheOutput() throws Exception {
    ProcessBuilder builder = new ProcessBuilder("echo", "saída");
    builder.environment().remove("PERL_BADLANG");
    builder.environment().put("LC_ALL", "xx_YY.UTF-8");

    assertThat(CappedCommand.run(builder)).isEqualTo(new CappedCommand.Result(0, "saída\n"));
  }

  /** O comando pode rodar um perl, e o aviso dele não é do líder. */
  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"", "0", "1"})
  void theCommandAndTheBuilderKeepTheirEnvironment(String localeWarning) throws Exception {
    ProcessBuilder builder = new ProcessBuilder("sh", "-c", "echo \"[${PERL_BADLANG-ausente}]\"");
    builder.environment().remove("PERL_BADLANG");
    if (localeWarning != null) {
      builder.environment().put("PERL_BADLANG", localeWarning);
    }
    Map<String, String> before = Map.copyOf(builder.environment());

    assertThat(CappedCommand.run(builder).output())
        .isEqualTo("[" + (localeWarning == null ? "ausente" : localeWarning) + "]\n");
    assertThat(builder.environment()).isEqualTo(before);
  }

  @Test
  void theSameBuilderRunsAgain() throws Exception {
    List<String> command = List.of("echo", "saída");
    ProcessBuilder builder = new ProcessBuilder(command);

    for (int i = 0; i < 2; i++) {
      assertThat(CappedCommand.run(builder, CEILING))
          .isEqualTo(new CappedCommand.Result(0, "saída\n"));
      assertThat(builder.command()).isEqualTo(command);
    }
  }

  /** O comando também volta ao builder quando nem o líder começa. */
  @Test
  void theBuilderKeepsItsCommandWhenTheLeaderDoesNotStart() {
    List<String> command = List.of("echo", "saída");
    ProcessBuilder builder =
        new ProcessBuilder(command).directory(outside.resolve("ausente").toFile());

    assertThatThrownBy(() -> CappedCommand.run(builder)).isInstanceOf(IOException.class);

    assertThat(builder.command()).isEqualTo(command);
  }

  /** Faz um commit que passa pelo hook dado e confere que o teto o encerrou. */
  private HookTestRepository assertEndedAtTheCeiling(String hook, String output) throws Exception {
    HookTestRepository git = HookTestRepository.create(repo, outside);
    Path hooks = Files.createDirectory(outside.resolve("hooks"));
    Files.writeString(hooks.resolve("commit-msg"), "#!/usr/bin/env bash\n" + hook);
    assertThat(hooks.resolve("commit-msg").toFile().setExecutable(true)).isTrue();
    // Só o hook deste teste, sem o pre-commit instalado, que precisa do gitleaks
    List<String> commit =
        List.of(
            "git",
            "-c",
            "core.hooksPath=" + hooks,
            "commit",
            "--allow-empty",
            "-m",
            "teste do teto");

    // O sleep dos hooks dura 300 s: sem o teto, a chamada estoura este limite
    assertTimeoutPreemptively(
        Duration.ofSeconds(60),
        () ->
            assertThatThrownBy(() -> git.run(commit, Map.of(), Set.of(), CEILING))
                .isInstanceOf(AssertionFailedError.class)
                .hasMessageContaining("O teto de 5 s encerrou o comando e os filhos dele: [git, ")
                .hasMessageContaining(output));
    return git;
  }

  /** Os processos que o hook anotou e que ainda estão vivos, com uma espera curta pelo fim. */
  private static List<Long> alive(Path pids) throws Exception {
    List<Long> noted =
        Stream.of(Files.readString(pids).strip().split(" ")).map(Long::valueOf).toList();
    List<Long> alive = noted;
    for (int attempt = 0; attempt < 50 && !alive.isEmpty(); attempt++) {
      Thread.sleep(100);
      alive =
          noted.stream()
              .filter(pid -> ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false))
              .toList();
    }
    return alive;
  }

  /** Com repetição, uma chave de pouca variedade passaria pelo gitleaks de vez em quando. */
  @Test
  void theFakeKeyNeverRepeatsACharacter() {
    for (int i = 0; i < 20; i++) {
      String key = HookTestRepository.fakeAwsKey();
      assertThat(key).matches("AK" + "IA[A-Z2-7]{16}");
      assertThat(key.substring(4).chars().distinct().count()).isEqualTo(16);
    }
  }
}
