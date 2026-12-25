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
        .contains("corta para agora mais esse prazo a trava da tarefa que passa dele")
        .contains("com a hora do banco", "O corte vai até o prazo, e não até agora")
        .contains("A trava dentro do prazo e a já vencida ficam como estão")
        .contains("vale para toda tarefa com trava")
        .contains("`okei.scheduler.lock.clock.anomaly`", "rótulo `task`")
        .contains("sem o instante nem o prazo");
  }

  /** Uma linha por tarefa, com o prazo da trava dela. */
  @Test
  void theWorstTimeOfEachTask() {
    assertThat(lock.lines().filter(line -> line.startsWith("| `")))
        .satisfiesExactly(
            line -> assertThat(line).startsWith("| `audit-anchor` | 5 min (").endsWith("| 1 min |"),
            line ->
                assertThat(line)
                    .startsWith("| `audit-anchor-conference` | 1 h (")
                    .contains("15 min na repetição da subida, 24 h no agendamento normal"),
            line -> assertThat(line).isEqualTo("| `keystore-rewrite` | 30 min | 15 min |"),
            line ->
                assertThat(line)
                    .startsWith("| `destruction-verifier` | 30 min |")
                    .contains("15 min na repetição da subida, 24 h no agendamento normal"));
    assertThat(lock)
        .contains("O pior tempo que a trava fica presa é o prazo máximo da tarefa")
        .contains("em até 1 h 15 min na conferência e 45 min no verificador")
        .contains("O checkpoint volta em cerca de 7 minutos, e a reescrita, em até 1 hora")
        .contains("o pior tempo sem rodar é de cerca de 48 horas");
  }

  /** A repetição única do relógio atrasado, quem a tolera e o caso em que ela para a âncora. */
  @Test
  void theSingleRepetitionOfALateClock() {
    assertThat(lock)
        .contains("atrasado e depois corrigido para a frente", "uma vez só")
        .contains("próprio de trava por tempo")
        .contains("A reescrita tem a trava da própria partição")
        .contains("a conferência e o verificador só leem e gravam a conclusão")
        .contains("a escrita condicional deixa uma só rodada gravar o id")
        .contains("`unconditional`", "`anchor_extra_version` e a parada do ambiente");
  }

  @Test
  void theManualCutIsOnlyForADefectAndAShorterTermNeedsTheOldInstancesStopped() {
    assertThat(lock)
        .contains("faz o mesmo que o `worker` faz sozinho", "`scheduler lock limit failed`")
        .contains("Fica só para o caso de um defeito impedir o corte")
        .contains("O prazo do corte é o da instância que tenta", "Pare as antigas antes");
  }
}
