package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** O que o guia docs/dev/pdf-de-terceiro.md precisa dizer, na seção certa, sem fixar a frase. */
class PdfThirdPartyDocsTest {

  private static String guide;

  @BeforeAll
  static void readGuide() throws IOException {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    guide =
        Files.readString(
            module.toAbsolutePath().getParent().resolve("docs/dev/pdf-de-terceiro.md"),
            StandardCharsets.UTF_8);
  }

  private static String section(String title) {
    int start = guide.indexOf("\n## " + title + "\n");
    assertThat(start).as(title).isPositive();
    int end = guide.indexOf("\n## ", start + 1);
    return end < 0 ? guide.substring(start) : guide.substring(start, end);
  }

  @Test
  void everyEntryOfTheGateIsExplained() {
    assertThat(section("Como abrir"))
        .contains("PdfGate", "`admit`", "`reopen`", "`openProduced`", "`CheckedPdf.openRevision`")
        .contains("`PdfIntake.inMemory`", "arquivo temporário", "SHA-256", "`try` com recursos");
  }

  @Test
  void everyPropertyIsListedWithItsRange() {
    assertThat(section("Configuração"))
        .contains(
            PdfGateSettings.MAX_MEMORY,
            PdfGateSettings.MAX_VALUES,
            PdfGateSettings.NAME_VOLUME,
            PdfGateSettings.LONGEST_WAIT,
            PdfGateSettings.OPEN_DOCUMENTS,
            PdfGateSettings.RESERVED_HEAP)
        .contains("16 MB a 160 MB", "10.000 a 10.000.000", "1 MB a 64 MB", "1 ms a 5 s")
        .contains("256 MiB em `api`", "384 MiB em `seal` e `validator`", "`-Xmx`");
  }

  @Test
  void theAnswerWhenBusyAndTheMetricsAreListed() {
    assertThat(section("Quando está ocupada"))
        .contains("`PdfBusyException`", "`503`", "`Retry-After`", "sem fila")
        .contains(
            PdfGateMetrics.OPEN_DOCUMENTS,
            PdfGateMetrics.RETAINED_NAMES,
            PdfGateMetrics.CLEANUP_PENDING,
            PdfGateMetrics.CLEANUPS,
            PdfGateMetrics.WAIT,
            PdfGateMetrics.REFUSALS);
  }

  /** O que a porta não segura fica escrito. */
  @Test
  void theLimitsOfTheProtectionAreDeclared() {
    assertThat(section("Limites"))
        .contains("que ninguém conhece ainda", "derrubar a instância", "Nenhum dado se perde")
        .contains("antes de cada um ser criado", "só limitam o tempo");
    assertThat(section("Quantos arquivos legítimos são recusados"))
        .contains(
            "digitalização",
            "não foi medida",
            "medida parcial",
            "sem a marcação de acessibilidade",
            "dividir",
            "e não a de linhas");
  }

  @Test
  void theStrictReadingItsToleranceAndItsRefusalsAreExplained() {
    assertThat(section("Um documento, uma abertura"))
        .contains("modo tolerante", "falta na tabela", "vale nulo", "`endobj`")
        .contains(
            "31 bits",
            "mais de 8 bytes",
            "tipo de entrada fora de 0, 1 e 2",
            "compara com a do PDFBox")
        .contains(
            "começam no mesmo lugar", "não o tem", "`/Prev`", "híbrido", "`xref 0 0`", "`/Root`")
        .contains("`startxref`", "duas gerações", "fluxo de objetos", "`/Length`")
        .contains(
            "em cada revisão, da tabela de referências ao `%%EOF`",
            "comentário nem byte nulo",
            "entrada de 19 bytes, com um LF só",
            "um espaço no fim da linha da faixa",
            "linhas de comentário com letras, algarismos e espaços",
            "erro de sintaxe")
        .contains(
            "marcou como livre",
            "árvore de estrutura",
            "`/SE`",
            "leitores divergem",
            "compressão está danificada")
        .contains("campo de assinatura liberado é recusado sempre", "`CheckedPdf.freedObjects`");
    assertThat(section("Memória dos nomes")).contains("pendente", "nunca segue sem a limpeza");
  }
}
