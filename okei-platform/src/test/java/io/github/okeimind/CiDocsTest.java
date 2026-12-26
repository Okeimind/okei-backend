package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Termos-chave do CI que precisam continuar no README e nos guias do outbox e do ambiente local: o
 * que cada job roda, os limites de tempo, o que pode ser pulado e o que conta como verde na main.
 * Os limites são conferidos contra o ci.yml.
 */
class CiDocsTest {

  private static String section(String file, String heading) throws IOException {
    String text = Files.readString(WorkflowFiles.ROOT.resolve(file), StandardCharsets.UTF_8);
    int start = text.indexOf("\n## " + heading + "\n");
    assertThat(start).as(file + " " + heading).isNotNegative();
    int end = text.indexOf("\n## ", start + 4);
    return end < 0 ? text.substring(start) : text.substring(start, end);
  }

  private static String jobLine(String job) throws IOException {
    return section("README.md", "CI")
        .lines()
        .filter(line -> line.startsWith("| `" + job + "` |"))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no line for " + job));
  }

  @Test
  void readmeDescribesEveryJobOfTheCi() throws IOException {
    Map<Object, Object> ci = WorkflowFiles.load("ci.yml");
    for (String job : WorkflowFiles.map(ci.get("jobs")).keySet()) {
      assertThat(jobLine(job))
          .contains(WorkflowFiles.job(ci, job).get("timeout-minutes") + " minutos");
    }
    assertThat(jobLine("build"))
        .contains(CiWorkflowTest.LOCAL_COMMAND, "sem o `OutboxConcurrencyIT`")
        .contains("sem as classes do `local-environment`")
        .contains("nenhum caso foi pulado fora da lista");
    assertThat(jobLine("outbox-stress")).contains("em paralelo", "200.000", "5.000");
    assertThat(jobLine("local-environment"))
        .contains("Em paralelo ao `build`", "sobe o Compose", "`-Dokei.local.required=true`")
        .contains(CiWorkflowTest.COMPOSE_CLASSES)
        .contains("a URL pré-assinada do sandbox é recusada no bucket de produção");
    assertThat(jobLine("result")).contains("`success`");
  }

  @Test
  void readmeSaysHowACaseMayBeSkipped() throws IOException {
    assertThat(section("README.md", "CI"))
        .contains("### Casos que podem ser pulados")
        .contains("um caso de integração pulado reprova o job")
        .contains("`scripts/ci-allowed-skips.txt`, uma lista fechada")
        .contains("a classe com o pacote, `#`, o caso, um espaço e o motivo")
        .contains("outro caso pulado da mesma classe reprova")
        .contains("a linha sem motivo, a repetida, a de classe ou caso que não existe nos fontes")
        .contains("a de caso que não foi pulado quando a classe rodou")
        .contains("escreva a linha com o motivo", "precisa de aprovação")
        .contains("Os cinco testes que falam com o Compose não entram nela")
        .contains("No `verify` local sem `-Dokei.local.required=true`", "continuam sendo pulados");
  }

  @Test
  void localEnvironmentGuideSaysWhatChangesOnTheCi() throws IOException {
    assertThat(section("docs/dev/ambiente-local.md", "Testes"))
        .contains("rodam no job `local-environment`")
        .contains(CiWorkflowTest.COMPOSE_CLASSES)
        .contains("a falta de um serviço reprova em vez de pular")
        .contains("a recusa da URL pré-assinada do sandbox no bucket de produção")
        .contains("ele falha se esse caso não rodar")
        .contains("lista fechada, com o motivo")
        .contains("sem `-Dokei.local.required=true` eles são pulados, com aviso");
  }

  @Test
  void readmeSaysWhatCountsAsGreenOnMain() throws IOException {
    assertThat(section("README.md", "CI"))
        .contains("### Quando a `main` está verde")
        .contains("push direto", "depois do push")
        .contains("`Resultado do CI`", "`ci.yml`", "`forbidden-terms.yml`", "última tentativa")
        .contains("cancelado, pulado ou ausente não conta como verde")
        .contains("scripts/ci-main-green.sh <commit>", "SHA completo", "Só a saída 0")
        .contains("| 0 |", "| 1 |", "| 2 |", "| 3 |");
  }

  @Test
  void readmeSaysWhereTheListOfTermsIsMandatory() throws IOException {
    assertThat(section("README.md", "CI"))
        .contains("O segredo é obrigatório no repositório original")
        .contains("o job falha se ele estiver ausente, vazio ou só com comentários")
        .contains("No pull request que vem de um fork, e dentro de um fork")
        .contains("ali o job avisa, pula essa varredura e termina verde");
  }

  @Test
  void outboxGuideSaysWhereEachVolumeRuns() throws IOException {
    assertThat(section("docs/dev/outbox.md", "Testes"))
        .contains("`outbox-stress`", "200.000", "5.000")
        .contains("O job `build` do CI não roda essa classe")
        .contains("O `verify` local roda")
        .contains("JaCoCo");
  }
}
