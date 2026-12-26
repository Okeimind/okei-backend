package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.shared.pdf.HostilePdfs;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.IntFunction;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * O custo estimado de cada tipo de valor é maior que o real: o arquivo que enche o teto só com ele
 * abre no piso de heap. O teste refaz a medida, e fica vermelho se o PDFBox passar a ocupar mais.
 */
class PdfMemoryEstimateIT {

  /** O piso sem a parte de cada uso no volume de nomes que pode estar à espera da limpeza. */
  private static final int DOCUMENT = 256 - 32;

  private static final int DOCUMENT_AND_REVISION = 384 - 32;

  /** Números livres isolados numa tabela em fluxo, logo abaixo do teto. */
  private static final int FREE_IN_STREAM = 580_000;

  /** Tamanho do arquivo híbrido só com números livres isolados, logo abaixo do teto. */
  private static final int HYBRID = 14_500_000;

  @TempDir private Path directory;

  /** Cada tipo, com a quantidade que fica logo abaixo do teto. */
  static Stream<Arguments> worstOfEachType() {
    return Stream.of(
        type("dictionary of one entry", 550_000, i -> "<</A 1>>"),
        type("dictionary that has just grown", 179_000, i -> dictionary(13)),
        type("array of one value", 850_000, i -> "[1]"),
        type("reference to an object that is not there", 805_000, i -> (i + 10) + " 0 R "),
        type("integer", 3_600_000, i -> "999 "),
        type("real number", 1_640_000, i -> ".5 "),
        type("string", 2_740_000, i -> "(1)"),
        type("name", 734_000, i -> "/" + Integer.toString(i, 36)));
  }

  private static Arguments type(String name, int count, IntFunction<String> value) {
    return Arguments.of(name, count, value);
  }

  private static String dictionary(int entries) {
    StringBuilder dictionary = new StringBuilder("<<");
    for (char key = 'a'; key < 'a' + entries; key++) {
      dictionary.append("/K").append(key).append(" 1");
    }
    return dictionary.append(">>").toString();
  }

  /** O vetor é alcançável a partir do catálogo, para o percurso do documento também passar nele. */
  private static HostilePdfs.Writer filled(int count, IntFunction<String> value) {
    StringBuilder values = new StringBuilder("[");
    IntStream.range(0, count).mapToObj(value).forEach(values::append);
    return new HostilePdfs.Writer()
        .body()
        .object(1, "<</Type/Catalog/Pages 2 0 R/Extra 4 0 R>>")
        .object(4, values.append(']').toString());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("worstOfEachType")
  void theFileThatFillsTheCeilingWithOneTypeOpensInTheFloor(
      String name, int count, IntFunction<String> value) throws Exception {
    Path file = Files.write(directory.resolve("worst.pdf"), filled(count, value).table());
    Path over =
        Files.write(directory.resolve("over.pdf"), filled(count + count / 25, value).table());

    assertThat(GateProcess.run(DOCUMENT, "admit", file)).startsWith("opened 1");
    assertThat(GateProcess.run(DOCUMENT, "admit", over)).startsWith("LIMIT_EXCEEDED");
  }

  /** O campo de formulário passa por outro percurso, com coleções próprias. */
  @Test
  void aFormFullOfFieldsOpensInTheFloor() throws Exception {
    byte[] form =
        new HostilePdfs.Writer()
            .body()
            .object(1, "<</Type/Catalog/Pages 2 0 R/AcroForm 4 0 R>>")
            .object(4, "<</Fields[" + "<<>>".repeat(660_000) + "]>>")
            .table();
    Path file = Files.write(directory.resolve("form.pdf"), form);

    assertThat(GateProcess.run(DOCUMENT, "admit", file)).startsWith("opened 1");
  }

  /** Cada número livre isolado é uma faixa guardada até o fim da leitura da tabela. */
  @Test
  void aTableOfScatteredFreeNumbersOpensInTheFloor() throws Exception {
    for (int count : new int[] {FREE_IN_STREAM, FREE_IN_STREAM + FREE_IN_STREAM / 25}) {
      StringBuilder index = new StringBuilder("0 5 ");
      IntStream.range(5, count).forEach(i -> index.append(2 * i).append(" 1 "));
      HostilePdfs.Writer pdf = new HostilePdfs.Writer().body();
      byte[] file =
          pdf.references(
              4,
              "/W[1 4 2]/Size 9000000/Filter/FlateDecode/Index[" + index + "]",
              HostilePdfs.deflate(pdf.rows(4, Map.of()), "\0", 7L * count));

      assertThat(GateProcess.run(DOCUMENT, "admit", Files.write(directory.resolve("f.pdf"), file)))
          .startsWith(count == FREE_IN_STREAM ? "opened 1" : "LIMIT_EXCEEDED");
    }
  }

  /** Na tabela em texto, cada faixa ocupa tanto que o tamanho do arquivo acaba antes da memória. */
  @Test
  void theLargestTableOfFreeNumbersInTextOpensInTheFloor() throws Exception {
    byte[] file = freeInText((int) TestPdfGate.MAX_BYTES - 500, "");

    assertThat(file).hasSizeGreaterThan((int) TestPdfGate.MAX_BYTES - 1000);
    assertThat(GateProcess.run(DOCUMENT, "admit", Files.write(directory.resolve("f.pdf"), file)))
        .startsWith("opened 1");
  }

  /** No arquivo híbrido as faixas da tabela em texto são guardadas duas vezes. */
  @Test
  void theFreeNumbersOfAHybridFileOpenInTheFloor() throws Exception {
    for (int size : new int[] {HYBRID, HYBRID + HYBRID / 25}) {
      byte[] file = freeInText(size, "/XRefStm ");

      assertThat(GateProcess.run(DOCUMENT, "admit", Files.write(directory.resolve("f.pdf"), file)))
          .startsWith(size == HYBRID ? "opened 1" : "LIMIT_EXCEEDED");
    }
  }

  /** Uma revisão que só libera números isolados, até o arquivo chegar ao tamanho pedido. */
  private static byte[] freeInText(int size, String hybrid) {
    HostilePdfs.Writer pdf = new HostilePdfs.Writer().body();
    int previous = pdf.size();
    pdf.table();
    String key = "";
    if (!hybrid.isEmpty()) {
      key = hybrid + pdf.size();
      pdf.raw("9 0 obj\n<</Type/XRef/W[1 1 1]/Index[9 1]/Size 10/Length 3>>\nstream\n");
      pdf.raw("\0\0\0\nendstream\nendobj\n");
    }
    int start = pdf.size();
    StringBuilder rows = new StringBuilder("xref\n");
    for (int i = 5; start + rows.length() < size - 150; i++) {
      rows.append(2 * i).append(" 1\n0000000000 00001 f\n");
    }
    pdf.raw(rows + "trailer\n<</Size 9/Root 1 0 R/Prev " + previous + key + ">>\n");
    pdf.raw("startxref\n" + start + "\n%%EOF\n");
    return pdf.bytes();
  }

  /** O selo e a validação leem uma revisão com o documento aberto: a heap deles é maior. */
  @Test
  void theWorstFileAndItsRevisionNeedTheLargerFloor() throws Exception {
    byte[] content = filled(550_000, i -> "<</A 1>>").update(3, "<</Type/Page/Parent 2 0 R>>");
    long first = new String(content, StandardCharsets.ISO_8859_1).indexOf("%%EOF") + 6;
    Path file = Files.write(directory.resolve("signed.pdf"), content);

    assertThat(GateProcess.run(256, "revision", file, first)).startsWith("OutOfMemoryError");
    assertThat(GateProcess.run(DOCUMENT_AND_REVISION, "revision", file, first))
        .startsWith("opened 1 and opened 1");
  }

  /** Relatório em tabela, marcado para acessibilidade: cada célula vira dois objetos. */
  @ParameterizedTest
  @ValueSource(ints = {2_800, 5_000})
  void aLargeAccessibleTableIsAccepted(int rows) throws Exception {
    Path file = Files.write(directory.resolve("table.pdf"), accessibleTable(rows));

    assertThat(GateProcess.run(256, "admit", file)).startsWith("opened 1");
  }

  /** Acima do teto, o motivo é o limite, e não o de arquivo inválido. */
  @Test
  void aTableAboveTheCeilingIsRefusedAsTooLarge() throws Exception {
    Path file = Files.write(directory.resolve("table.pdf"), accessibleTable(9_300));

    assertThat(GateProcess.run(256, "admit", file)).startsWith("LIMIT_EXCEEDED");
  }

  /** Quem recusa pelo tamanho é a memória; o teto de objetos só limita o tempo. */
  @Test
  void manySmallObjectsFitTheMemory() throws Exception {
    HostilePdfs.Writer pdf = new HostilePdfs.Writer().body();
    IntStream.range(4, 300_000).forEach(number -> pdf.object(number, "0"));
    Path file = Files.write(directory.resolve("objects.pdf"), pdf.table());

    assertThat(GateProcess.run(DOCUMENT, "admit", file)).startsWith("opened 1");
  }

  /** A árvore de estrutura que um navegador escreve para uma tabela de oito colunas. */
  private static byte[] accessibleTable(int rows) {
    HostilePdfs.Writer pdf =
        new HostilePdfs.Writer()
            .body()
            .object(1, "<</Type/Catalog/Pages 2 0 R/StructTreeRoot 4 0 R>>");
    StringBuilder kids = new StringBuilder();
    int next = 6;
    for (int row = 0; row < rows; row++) {
      int line = next++;
      StringBuilder cells = new StringBuilder();
      for (int column = 0; column < 8; column++) {
        int cell = next++;
        int content = next++;
        cells.append(cell).append(" 0 R ");
        pdf.object(
            cell,
            "<</Type/StructElem/S/TD/P %d 0 R/K %d 0 R/A[<</O/Table/Headers[]>><</O/Table/RowSpan 1>><</O/Table/ColSpan 1>>]>>"
                .formatted(line, content));
        pdf.object(
            content,
            "<</Type/StructElem/S/NonStruct/P %d 0 R/Pg 3 0 R/K %d>>".formatted(cell, column));
      }
      pdf.object(line, "<</Type/StructElem/S/TR/P 5 0 R/K[" + cells + "]>>");
      kids.append(line).append(" 0 R ");
    }
    return pdf.object(4, "<</Type/StructTreeRoot/K 5 0 R>>")
        .object(5, "<</Type/StructElem/S/Table/P 4 0 R/K[" + kids + "]>>")
        .table();
  }
}
