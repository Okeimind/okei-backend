package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Termos-chave da devolução do job que não começou, na seção da parada do {@code jobs.md}. */
class JobReleaseDocsTest {

  private static String stop;

  @BeforeAll
  static void readGuide() throws IOException {
    Path root =
        Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
            .toAbsolutePath()
            .getParent();
    String guide = Files.readString(root.resolve("docs/dev/jobs.md"), StandardCharsets.UTF_8);
    int start = guide.indexOf("\n## A parada do worker\n");
    assertThat(start).isNotNegative();
    stop = guide.substring(start, guide.indexOf("\n## ", start + 4));
  }

  @Test
  void theStopReleasesTheJobThatDidNotStartWithoutSpendingTheAttempt() {
    assertThat(stop)
        .contains("devolve à fila sem gastar a tentativa", "`release_job` com o token do lease")
        .contains("O job já começado nunca é devolvido", "troca atômica")
        .contains("vale para o modo de uma transação", "reivindica um job por vez")
        .doesNotContain("perdem a tentativa", "não existe nesta versão");
  }

  @Test
  void theReleaseHasAReserveAtTheEndOfThePhaseAndALimit() {
    assertThat(stop)
        .contains("`okei.jobs.release-reserve`", "Nos últimos 5 s", "com o pool de conexões aberto")
        .contains("A que não cabe na reserva", "banco lento", "pool sem conexão")
        .contains("se o `COMMIT` da devolução entrou e a resposta não chegou")
        .contains("O job em curso tem o prazo inteiro da fase", "Sem job a devolver");
  }

  @Test
  void aCrashStillWaitsForTheLeaseAndSpendsTheAttempt() {
    assertThat(stop)
        .contains("queda bruta", "o lease vence, a tentativa fica gasta", "`lease expired`");
  }

  @Test
  void theReleaseIsNotForAJobWithoutRoomNow() {
    assertThat(stop)
        .contains("serve à parada do processo", "falta de vaga")
        .contains("`reschedule_job`, com atraso", "sem pausa");
  }

  @Test
  void theLogAndTheMetricHaveAClosedListOfResults() {
    assertThat(stop)
        .contains("`" + JobReleaser.METRIC + "`", "`released`", "`refused`", "`failed`");
  }
}
