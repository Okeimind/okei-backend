package io.github.okeimind.shared.pdf;

import static io.github.okeimind.shared.pdf.HostilePdfs.ascii;
import static io.github.okeimind.shared.pdf.TestPdfs.LIMITS;
import static io.github.okeimind.shared.pdf.TestPdfs.open;
import static io.github.okeimind.shared.pdf.TestPdfs.pdf;
import static io.github.okeimind.shared.pdf.TestPdfs.refusal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObjectKey;
import org.apache.pdfbox.cos.COSString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

/** A leitura estrita: o que segue o formato abre, e o que pediria reparo é recusado. */
@Timeout(60)
class StrictPdfParserTest {

  @Test
  void aCleanFileOpensAndItsPagesAreCounted() throws IOException {
    try (BoundedPdf opened = open(HostilePdfs.clean(), LIMITS)) {
      opened.checkWholeFile();
      assertThat(opened.pages()).hasSize(1);
      assertThat(opened.document().getNumberOfPages()).isEqualTo(1);
    }
  }

  @Test
  void pagesAreCountedByWalkingTheTree() throws IOException {
    assertThat(refusal(pages(3, 3), LIMITS)).isNull();
    assertThat(refusal(pages(3, 9999), LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
    assertThat(refusal(pages(4, 1), LIMITS)).isEqualTo(PdfRefusal.LIMIT_EXCEEDED);
    assertThat(refusal(pages(0, 0), LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
  }

  private static byte[] pages(int count, int declared) {
    StringBuilder kids = new StringBuilder();
    HostilePdfs.Writer pdf = pdf().object(1, "<</Type/Catalog/Pages 2 0 R>>");
    for (int i = 0; i < count; i++) {
      kids.append(10 + i).append(" 0 R ");
      pdf.object(10 + i, "<</Type/Page/Parent 2 0 R>>");
    }
    return pdf.object(2, "<</Type/Pages/Kids[" + kids + "]/Count " + declared + ">>").table();
  }

  private static final String NODE = "<</Type/Pages/Parent 2 0 R/Kids[4 0 R]/Count 1>>";
  private static final String PAGE = "<</Type/Page/Parent 3 0 R>>";

  /** Uma raiz, um nó e uma página, com um objeto trocado. */
  private static byte[] tree(int number, String value) {
    String[] objects = {
      "<</Type/Catalog/Pages 2 0 R>>", "<</Type/Pages/Kids[3 0 R]/Count 1>>", NODE, PAGE, "1"
    };
    objects[number - 1] = value;
    HostilePdfs.Writer pdf = pdf();
    for (int i = 0; i < objects.length; i++) {
      pdf.object(i + 1, objects[i]);
    }
    return pdf.table();
  }

  @ParameterizedTest(name = "{1}")
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          3 | <</Type/Pages/Parent 2 0 R/Kids[2 0 R]/Count 1>>
          3 | <</Type/Pages/Parent 2 0 R/Kids[4 0 R 4 0 R]/Count 2>>
          3 | <</Type/Pages/Parent 2 0 R/Kids[4 0 R null]/Count 1>>
          3 | <</Type/Pages/Parent 2 0 R/Kids 4 0 R/Count 1>>
          3 | <</Type/Pages/Parent 2 0 R/Count 1>>
          3 | <</Type/Pages/Parent 1 0 R/Kids[4 0 R]/Count 1>>
          3 | <</Type/Pages/Kids[4 0 R]/Count 1>>
          3 | <</Type/Page/Parent 2 0 R/Kids[4 0 R]/Count 1>>
          3 | <</Parent 2 0 R/Kids[4 0 R]/Count 1>>
          3 | <</Type/Pages/Parent 2 0 R/Kids[4 0 R]>>
          3 | <</Type/Pages/Parent 2 0 R/Kids[4 0 R]/Count 0>>
          3 | <</Type/Pages/Parent 2 0 R/Kids[4 0 R]/Count 2>>
          3 | <</Type/Pages/Parent 2 0 R/Kids[4 0 R]/Count -1>>
          3 | <</Type/Pages/Parent 2 0 R/Kids[4 0 R]/Count 1.0>>
          2 | <</Type/Pages/Kids[3 0 R]/Count 2>>
          2 | <</Type/Pages/Kids[3 0 R]/Count 1/Parent 5 0 R>>
          4 | <</Type/Page>>
          4 | <</Type/Page/Parent null>>
          4 | <</Type/Page/Parent 2 0 R>>
          4 | <</Type/Page/Parent 4 0 R>>
          4 | <</Type/Pages/Parent 3 0 R>>
          4 | <</Type/Foo/Parent 3 0 R>>
          4 | <</Parent 3 0 R>>
          4 | 7
          """)
  void aBrokenPageTreeIsMalformed(int number, String value) throws IOException {
    assertThat(refusal(tree(3, NODE), LIMITS)).isNull();
    assertThat(refusal(tree(number, value), LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
  }

  @Test
  void theCountMayComeByReference() throws IOException {
    byte[] pdf = tree(3, "<</Type/Pages/Parent 2 0 R/Kids[4 0 R]/Count 5 0 R>>");
    assertThat(refusal(pdf, LIMITS)).isNull();
  }

  /** A soma do {@code /Count} fecha, e só a repetição recusa o arquivo. */
  @Test
  void aPageListedTwiceIsMalformedEvenWhenTheCountAddsUp() throws IOException {
    for (String kids : new String[] {"[3 0 R]/Count 1", "[3 0 R 3 0 R]/Count 2"}) {
      byte[] pdf = pdf().body().object(2, "<</Type/Pages/Kids" + kids + ">>").table();
      assertThat(refusal(pdf, LIMITS))
          .as(kids)
          .isEqualTo(kids.endsWith("2") ? PdfRefusal.MALFORMED : null);
    }
  }

  @Test
  void aDeepPageTreeIsRefused() throws IOException {
    int deepest = LIMITS.depth();
    for (int nodes : new int[] {deepest - 1, deepest}) {
      HostilePdfs.Writer pdf = pdf().object(1, "<</Type/Catalog/Pages 2 0 R>>");
      String parent = "";
      for (int i = 2; i < nodes + 2; i++) {
        pdf.object(i, "<</Type/Pages" + parent + "/Kids[" + (i + 1) + " 0 R]/Count 1>>");
        parent = "/Parent " + i + " 0 R";
      }
      assertThat(refusal(pdf.object(nodes + 2, "<</Type/Page" + parent + ">>").table(), LIMITS))
          .isEqualTo(nodes < deepest ? null : PdfRefusal.LIMIT_EXCEEDED);
    }
  }

  static Stream<Arguments> malformed() {
    byte[] clean = HostilePdfs.clean();
    String text = new String(clean, StandardCharsets.ISO_8859_1);
    return Stream.of(
        Arguments.of("truncated", Arrays.copyOf(clean, clean.length / 2)),
        Arguments.of(
            "startxref beyond the end",
            ascii(text.replaceAll("startxref\n\\d+", "startxref\n999999"))),
        Arguments.of("wrong offset", ascii(text.replaceFirst("0000000009 ", "0000000011 "))),
        Arguments.of("no catalog", ascii(text.replace("/Root 1 0 R", ""))),
        Arguments.of(
            "object cut in the middle of a stream",
            pdf().body().object(4, "<</Length 50>>\nstream\nabc").table()),
        Arguments.of("unknown filter", pdf().body().stream(4, "/Filter/Nope", ascii("x")).table()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("malformed")
  void aBrokenStructureIsMalformed(String name, byte[] pdf) throws IOException {
    assertThat(refusal(pdf, LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
  }

  // Fim de objeto

  /**
   * Um gerador conhecido omite o {@code endobj}. O arquivo abre quando o objeto termina no mesmo
   * lugar para qualquer leitor: valor completo, espaço ou comentário e o marco que a tabela aponta.
   */
  @Test
  void aMissingEndobjIsAcceptedBeforeAMarkTheTablePointsTo() throws IOException {
    for (String value :
        List.of(
            "[1 2]", "<</A 1>>", "7", "/Name", "(text)", "<</Length 3>>\nstream\nabc\nendstream")) {
      for (String gap : List.of("\n", " \r\n\t", "\n%comment\n")) {
        assertThat(refusal(pdf().body().unended(4, value + gap).object(5, "1").table(), LIMITS))
            .as(value)
            .isNull();
        assertThat(refusal(pdf().body().unended(4, value + gap).table(), LIMITS)).isNull();
      }
    }
  }

  static Stream<Arguments> ambiguousEnds() {
    return Stream.of(
        Arguments.of("token before the next header", unended("[1 2] 3\n").object(5, "1").table()),
        Arguments.of("word before the next header", unended("7 x\n").object(5, "1").table()),
        Arguments.of(
            "header of another number",
            unended("7\n").raw("6 0 obj\nnull\nendobj\n").object(5, "1").table()),
        Arguments.of(
            "header out of the place the table says",
            shiftedOffset(unended("7\n").object(5, "1").table())),
        Arguments.of("trailer without a table", unended("7\n").raw("trailer\n").table()),
        Arguments.of("end of file", ascii("%PDF-1.7\n4 0 obj\n7\n")),
        Arguments.of(
            "wrong length",
            unended("<</Length 2>>\nstream\nabc\nendstream\n").object(5, "1").table()));
  }

  private static HostilePdfs.Writer unended(String content) {
    return pdf().body().unended(4, content);
  }

  /** O objeto 5 continua legível, mas a tabela aponta um byte antes do cabeçalho dele. */
  private static byte[] shiftedOffset(byte[] pdf) {
    String text = new String(pdf, StandardCharsets.ISO_8859_1);
    int header = text.indexOf("5 0 obj");
    return ascii(
        text.replace("%010d 00000 n".formatted(header), "%010d 00000 n".formatted(header - 1)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("ambiguousEnds")
  void aMissingEndobjBeforeAnythingElseIsMalformed(String name, byte[] pdf) throws IOException {
    assertThat(refusal(pdf, LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
  }

  /** O PDFBox procuraria o fim do fluxo no conteúdo, mesmo no modo estrito. */
  @Test
  void aWrongStreamLengthIsMalformed() throws IOException {
    for (String length : List.of("/Length 2", "/Length 9", "/Length -1", "/Length(3)", "")) {
      byte[] pdf = pdf().body().object(4, "<<" + length + ">>\nstream\nabc\nendstream").table();
      assertThat(refusal(pdf, LIMITS)).as(length).isEqualTo(PdfRefusal.MALFORMED);
    }
  }

  // Fim de arquivo

  @Test
  void onlyAFewBlanksMayFollowTheEndOfFileMarker() throws IOException {
    String clean = new String(HostilePdfs.clean(), StandardCharsets.ISO_8859_1).stripTrailing();
    for (String end :
        List.of("", "\n", "\r\n", " \t\r\n", "\f\n", " ".repeat(512), "\u0000".repeat(512))) {
      assertThat(refusal(ascii(clean + end), LIMITS)).isNull();
    }
    for (String end :
        List.of(
            "x",
            " ".repeat(513),
            "\u0000".repeat(513),
            "\nx",
            "%comment\n",
            "startxref\n9\n",
            "startxref\n9\n%%EOF x",
            "4 0 obj null endobj\n",
            "startxref")) {
      assertThat(refusal(ascii(clean + end), LIMITS)).as(end).isEqualTo(PdfRefusal.MALFORMED);
    }
    assertThat(refusal(ascii(clean.replace("%%EOF", "9 %%EOF")), LIMITS))
        .isEqualTo(PdfRefusal.MALFORMED);
  }

  /** Uma revisão nova no fim do arquivo é o uso normal do formato. */
  @Test
  void anIncrementalUpdateOpensWithTheLastRevision() throws IOException {
    byte[] pdf = pdf().body().object(4, "(old)").update(4, "(new)");
    try (BoundedPdf opened = open(pdf, LIMITS)) {
      opened.checkWholeFile();
      COSBase value =
          opened.document().getDocument().getObjectFromPool(new COSObjectKey(4, 0)).getObject();
      assertThat(((COSString) value).getString()).isEqualTo("new");
    }
  }

  // Tabela de referências

  /** Dois objetos de verdade com o número 5, e a tabela que lista um ou os dois. */
  private static byte[] twoObjects(int generation, boolean both, boolean update) {
    HostilePdfs.Writer pdf =
        pdf()
            .body()
            .object(4, "(first)")
            .object(1, "<</Type/Catalog/Pages 2 0 R/Extra 4 0 R>>")
            .raw("4 " + generation + " obj\n(second)\nendobj\n");
    byte[] content = update ? pdf.update(1, "<</Type/Catalog/Pages 2 0 R>>") : pdf.table();
    if (!both) {
      return content;
    }
    String text = new String(content, StandardCharsets.ISO_8859_1);
    String entry =
        "4 1\n%010d %05d n \n"
            .formatted(text.indexOf("4 " + generation + " obj\n(second)"), generation);
    int at = text.lastIndexOf("trailer");
    return ascii(text.substring(0, at) + entry + text.substring(at));
  }

  @Test
  void aNumberTwiceInTheSameTableIsMalformed() throws IOException {
    assertThat(refusal(twoObjects(0, false, false), LIMITS)).isNull();
    assertThat(refusal(twoObjects(0, true, false), LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
    // Na revisão seguinte, o mesmo número é uma redefinição.
    assertThat(refusal(twoObjects(0, true, true), LIMITS)).isNull();
  }

  @Test
  void aNumberWithTwoGenerationsIsMalformed() throws IOException {
    assertThat(refusal(twoObjects(1, false, true), LIMITS)).isNull();
    assertThat(refusal(twoObjects(1, true, false), LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
    assertThat(refusal(twoObjects(1, true, true), LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
  }

  @Test
  void aNumberTwiceInAReferenceStreamIsMalformed() throws IOException {
    for (String index : List.of("0 5", "0 5 3 1")) {
      HostilePdfs.Writer pdf = pdf().body();
      byte[] rows = pdf.rows(4, Map.of());
      byte[] repeated =
          index.equals("0 5")
              ? rows
              : HostilePdfs.concat(rows, java.util.Arrays.copyOfRange(rows, 21, 28));
      byte[] content = pdf.references(4, "/W[1 4 2]/Size 5/Index[" + index + "]", repeated);
      assertThat(refusal(content, LIMITS))
          .as(index)
          .isEqualTo(index.equals("0 5") ? null : PdfRefusal.MALFORMED);
    }
  }

  // Fluxos de objetos

  @Test
  void aNumberRepeatedInAnObjectStreamIsMalformed() throws IOException {
    assertThat(refusal(compressed("6 0 7 5 ", "[10] [20]", List.of(6, 7), List.of()), LIMITS))
        .isNull();
    assertThat(refusal(compressed("6 0 6 5 ", "[10] [20]", List.of(6), List.of()), LIMITS))
        .isEqualTo(PdfRefusal.MALFORMED);
    assertThat(refusal(compressed("6 0 6 0 ", "[10] [20]", List.of(6), List.of()), LIMITS))
        .isEqualTo(PdfRefusal.MALFORMED);
  }

  /** A conferência do índice não vê este caso: a tabela não aponta o número repetido. */
  @Test
  void aRepeatedNumberThatTheTableDoesNotListIsMalformed() throws IOException {
    String body = "[10] [20] [30]";
    assertThat(refusal(compressed("6 0 7 5 8 10 ", body, List.of(6), List.of()), LIMITS)).isNull();
    assertThat(refusal(compressed("6 0 7 5 7 10 ", body, List.of(6), List.of()), LIMITS))
        .isEqualTo(PdfRefusal.MALFORMED);
  }

  @Test
  void aNumberInTwoObjectStreamsOfTheSameRevisionIsMalformed() throws IOException {
    assertThat(refusal(compressed("6 0 ", "[10]", List.of(6), List.of(7)), LIMITS)).isNull();
    assertThat(refusal(compressed("6 0 7 5 ", "[10] [20]", List.of(6), List.of(7)), LIMITS))
        .isEqualTo(PdfRefusal.MALFORMED);
  }

  /**
   * As posições fora de ordem existem em arquivo legítimo; sem sobreposição, a leitura é uma só.
   */
  @Test
  void eachCompressedObjectIsReadWhereTheHeaderSays() throws IOException {
    for (String[] file :
        new String[][] {
          {"6 0 7 4 ", "[10][20]"},
          {"6 0 7 4 ", "[10]  [20]"},
          {"6 1 7 8 ", " [10] 5 [20]"},
          {"6 5 7 0 ", "[20] [10]"}
        }) {
      byte[] pdf = compressed(file[0], file[1], List.of(6, 7), List.of());
      assertThat(refusal(pdf, LIMITS)).as(file[1]).isNull();
      try (BoundedPdf opened = open(pdf, LIMITS)) {
        assertThat(firstNumber(opened, 6)).as(file[1]).isEqualTo(10);
        assertThat(firstNumber(opened, 7)).as(file[1]).isEqualTo(20);
      }
    }
  }

  /** O PDFBox troca por nulo um dos objetos que começam no mesmo lugar. */
  @Test
  void compressedObjectsThatOverlapAreRefused() throws IOException {
    for (String[] file :
        new String[][] {
          {"6 0 7 0 ", "[20]"}, {"6 0 7 6 ", "[10 0 [20]]"}, {"6 6 7 0 ", "[10 0 [20]]"}
        }) {
      assertThat(refusal(compressed(file[0], file[1], List.of(6, 7), List.of()), LIMITS))
          .as(file[0])
          .isEqualTo(PdfRefusal.MALFORMED);
    }
  }

  /** O cabeçalho do fluxo passa do começo dos objetos, e as posições escritas compensam. */
  @Test
  void aHeaderLongerThanItsSizeIsRefused() throws IOException {
    for (int first : new int[] {4, 2}) {
      HostilePdfs.Writer pdf = pdf().body();
      pdf.stream(5, "/Type/ObjStm/N 1/First " + first, ascii("6 " + (4 - first) + " [10]"));
      byte[] file =
          pdf.references(9, "/W[1 4 2]/Size 10", pdf.rows(9, Map.of(6, new int[] {5, 0})));
      assertThat(refusal(file, LIMITS))
          .as("first " + first)
          .isEqualTo(first == 4 ? null : PdfRefusal.MALFORMED);
    }
  }

  /** Há leitor que segue o lugar que a tabela dá, e não o número escrito no fluxo. */
  @Test
  void aCompressedObjectWithTheIndexOfAnotherIsRefused() throws IOException {
    assertThat(refusal(compressed("6 0 7 5 ", "[10] [20]", List.of(6, 7), List.of()), LIMITS))
        .isNull();
    assertThat(refusal(compressed("6 0 7 5 ", "[10] [20]", List.of(7, 6), List.of()), LIMITS))
        .isEqualTo(PdfRefusal.MALFORMED);
  }

  private static int firstNumber(BoundedPdf pdf, long number) throws IOException {
    COSBase value =
        pdf.document().getDocument().getObjectFromPool(new COSObjectKey(number, 0)).getObject();
    return value instanceof COSArray array ? array.getInt(0) : -1;
  }

  /**
   * A tabela diz que o objeto está no fluxo, e o fluxo não o tem: cada leitor segue um dos dois.
   */
  @Test
  void anObjectMissingFromItsStreamIsRefused() throws IOException {
    assertThat(refusal(compressed("6 0 ", "[10]", List.of(6, 7), List.of()), LIMITS))
        .isEqualTo(PdfRefusal.MALFORMED);
    assertThat(refusal(compressed("6 0 7 90 ", "[10]", List.of(6, 7), List.of()), LIMITS))
        .isEqualTo(PdfRefusal.MALFORMED);
  }

  /** O fluxo 5 guarda {@code header}; o 8, se pedido, guarda o objeto 7. */
  private static byte[] compressed(
      String header, String body, List<Integer> inFirst, List<Integer> inSecond) {
    HostilePdfs.Writer pdf = pdf().body();
    Map<Integer, int[]> rows = new HashMap<>();
    pdf.stream(
        5,
        "/Type/ObjStm/N " + header.split(" ").length / 2 + "/First " + header.length(),
        ascii(header + body));
    inFirst.forEach(number -> rows.put(number, new int[] {5, inFirst.indexOf(number)}));
    if (!inSecond.isEmpty()) {
      pdf.stream(8, "/Type/ObjStm/N 1/First 4", ascii("7 0 [30]"));
      inSecond.forEach(number -> rows.put(number, new int[] {8, 0}));
    }
    return pdf.references(9, "/W[1 4 2]/Size 10", pdf.rows(9, rows));
  }

  @Test
  void anythingBeforeTheHeaderIsNotAPdf() throws IOException {
    for (byte[] content :
        List.of(
            new byte[0],
            ascii("PK\u0003\u0004"),
            ascii("%PDF"),
            HostilePdfs.concat(ascii("\n"), HostilePdfs.clean()))) {
      assertThat(refusal(content, LIMITS)).isEqualTo(PdfRefusal.NOT_PDF);
    }
  }

  @Test
  void anyEncryptEntryIsRefused() throws IOException {
    for (String value : List.of("<</Filter/Standard/V 1/R 2/P -4>>", "9 0 R", "<<>>")) {
      assertThat(refusal(pdf().body().trailer("/Encrypt " + value).table(), LIMITS))
          .as(value)
          .isEqualTo(PdfRefusal.ENCRYPTED);
    }
  }

  /** A leitura tardia de um objeto quebrado recusa, em vez de devolver nulo como o PDFBox faz. */
  @Test
  void aBrokenObjectReadLaterIsRefusedAndNotReplacedByNull() throws IOException {
    byte[] pdf =
        pdf()
            .object(1, "<</Type/Catalog/Pages 2 0 R/Extra 4 0 R>>")
            .object(2, "<</Type/Pages/Kids[3 0 R]>>")
            .object(3, "<</Type/Page>>")
            .object(4, "<</Length 50>>\nstream\nabc")
            .table();
    try (BoundedPdf opened = open(pdf, LIMITS)) {
      var catalog = opened.document().getDocumentCatalog().getCOSObject();
      assertThatThrownBy(() -> catalog.getDictionaryObject(COSName.getPDFName("Extra")))
          .isInstanceOf(PdfRefusedException.class);
    }
  }

  @Test
  void anInterruptedReadStops() throws IOException {
    Thread.currentThread().interrupt();
    assertThat(refusal(HostilePdfs.clean(), LIMITS)).isEqualTo(PdfRefusal.INTERRUPTED);
    assertThat(Thread.interrupted()).isTrue();
    assertThat(refusal(HostilePdfs.clean(), LIMITS)).isNull();
  }

  @Test
  void theNameMemoryIsReleasedOnEveryWayOut() throws IOException {
    refusal(HostilePdfs.ownNames("a", 50), LIMITS);
    assertThat(BoundedPdf.nameMemory().retainedBytes()).isZero();
    refusal(HostilePdfs.ownNames("b", 5000), LIMITS);
    assertThat(BoundedPdf.nameMemory().retainedBytes()).isZero();
    refusal(new byte[0], LIMITS);
    assertThat(BoundedPdf.nameMemory().retainedBytes()).isZero();
  }

  @Test
  void closingTwiceIsTheSameAsOnce() throws IOException {
    BoundedPdf opened = open(HostilePdfs.clean(), LIMITS);
    opened.close();
    assertThatCode(opened::close).doesNotThrowAnyException();
    assertThat(refusal(HostilePdfs.clean(), LIMITS)).isNull();
  }

  @Test
  void limitsArePositive() {
    assertThatIllegalArgumentException().isThrownBy(() -> new PdfLimits(0, 1, 1, 1, 1, 1, 1, 1));
    assertThatIllegalArgumentException().isThrownBy(() -> new PdfLimits(1, 1, 1, 0, 1, 1, 1, 1));
  }
}
