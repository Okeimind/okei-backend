package io.github.okeimind.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** O que o guia da âncora diz da trava das tarefas agendadas, com os valores fixos aqui. */
class SchedulerLockDocsTest {

  private static String lock;

  @BeforeAll
  static void readGuide() throws IOException {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    String guide =
        Files.readString(
            module.toAbsolutePath().getParent().resolve("docs/dev/anchor.md"),
            StandardCharsets.UTF_8);
    String title = "### Trava presa e o pior tempo sem rodar\n";
    assertThat(guide).containsOnlyOnce(title);
    String rest = guide.substring(guide.indexOf(title) + title.length());
    lock = rest.substring(0, rest.indexOf("\n## "));
  }

  @Test
  void whatTheLimitCutsAndWhatItLeavesAlone() {
    assertThat(lock)
        .contains("corta para agora mais esse teto a trava da tarefa que passa dele")
        .contains("com a hora do banco", "O corte vai até o teto, e não até agora")
        .contains("A trava dentro do teto e a já vencida ficam como estão")
        .contains("vale para toda tarefa com trava")
        .contains("e não o prazo configurado", "como numa implantação gradual")
        .contains("não cortam a trava em uso uma da outra")
        .contains("`okei.scheduler.lock.clock.anomaly`", "rótulo `task`")
        .contains("sem o instante nem o prazo");
  }

  @Test
  void theSingleRetryAfterTheCut() {
    assertThat(lock)
        .contains("agenda uma tentativa única para 1 minuto depois do novo prazo")
        .contains("não se repete, e o agendamento normal não muda")
        .contains(
            "`scheduler lock retry scheduled`",
            "`scheduler lock retry failed`",
            "`scheduler lock retry ended by the shutdown`");
  }

  /** Uma linha por tarefa, com o teto da trava dela e o teto mais 1 minuto. */
  @Test
  void theWorstTimeOfEachTask() {
    assertThat(lock)
        .contains("O pior tempo sem rodar depois de corrigido o relógio, contado da primeira")
        .contains("é o teto da trava mais 1 minuto")
        .contains("em até 1 h 15 min na conferência e 45 min no verificador")
        .doesNotContain("48 horas");
    assertThat(lock.lines().filter(line -> line.startsWith("| `")))
        .containsExactly(
            "| `audit-anchor` | 15 min (`okei.audit.anchor.lock-at-most-for`) | 16 min |",
            "| `audit-anchor-conference` | 2 h"
                + " (`okei.audit.anchor.conference-lock-at-most-for`) | 2 h 1 min |",
            "| `keystore-rewrite` | 30 min | 31 min |",
            "| `destruction-verifier` | 30 min | 31 min |",
            "| `main-trigger-guard` | 10 min | 11 min |");
  }

  /** A repetição única do relógio atrasado, quem a tolera e o caso em que ela para a âncora. */
  @Test
  void theSingleRepetitionOfALateClock() {
    assertThat(lock)
        .contains("atrasado e depois corrigido para a frente", "uma vez só")
        .contains("próprio de trava por tempo")
        .contains("`locked_by` o nome da máquina e um sufixo aleatório", "nem no mesmo processo")
        .contains("pelo nome da tarefa e pelo prazo, qualquer que seja o dono")
        .contains("A reescrita tem a trava da própria partição")
        .contains("a conferência e o verificador só leem e gravam a conclusão")
        .contains("a escrita condicional recusa a segunda gravação", "o ambiente segue")
        .contains(
            "`unconditional`",
            "ou que a aceita e a ignora",
            "não grava se ela já aparece na listagem",
            "sem fechá-la")
        .contains("`anchor_extra_version` e a parada do ambiente")
        .contains("reconhecer a parada não o destrava")
        .doesNotContain("até o operador investigar e reconhecer");
  }

  @Test
  void theManualCutIsOnlyForADefectAndUsesTheCeiling() {
    assertThat(lock)
        .contains("faz o mesmo que o `worker` faz sozinho", "`scheduler lock limit failed`")
        .contains("Fica só para o caso de um defeito impedir o corte")
        .contains("O intervalo é o teto da trava da tarefa")
        .doesNotContain("Pare as antigas");
  }
}
