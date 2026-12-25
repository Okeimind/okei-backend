package io.github.okeimind.shared.pdf;

import static io.github.okeimind.shared.pdf.HostilePdfs.ascii;
import static io.github.okeimind.shared.pdf.HostilePdfs.deflate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Cada limite, com o arquivo logo acima dele e o logo abaixo, e as recusas de estrutura. */
@Timeout(60)
class BoundedPdfTest {

  private static final int STREAM = 20_000;
  private static final PdfLimits LIMITS = new PdfLimits(3, 20, 400, STREAM, 50_000, 4, 8);

  /** Abre, lê tudo e conta as páginas. Devolve o motivo da recusa, ou nulo. */
  private static @Nullable PdfRefusal refusal(byte[] pdf, PdfLimits limits) throws IOException {
    try (BoundedPdf opened = open(pdf, limits)) {
      opened.checkWholeFile();
      opened.pages();
      return null;
    } catch (PdfRefusedException e) {
      assertThat(e.getCause()).isNull();
      return e.refusal();
    }
  }

  private static BoundedPdf open(byte[] pdf, PdfLimits limits) throws IOException {
    return BoundedPdf.open(
        new RandomAccessReadBuffer(pdf), limits, IOUtils.createMemoryOnlyStreamCache());
  }

  private static HostilePdfs.Writer pdf() {
    return new HostilePdfs.Writer();
  }

  @Test
  void aCleanFileOpensAndItsPagesAreCounted() throws IOException {
    try (BoundedPdf opened = open(HostilePdfs.clean(), LIMITS)) {
      opened.checkWholeFile();
      assertThat(opened.pages()).hasSize(1);
      assertThat(opened.document().getNumberOfPages()).isEqualTo(1);
    }
  }

  static Stream<Arguments> bombs() {
    return Stream.of(
        Arguments.of("reference stream", HostilePdfs.referenceStreamBomb(STREAM)),
        Arguments.of("object stream", HostilePdfs.objectStreamBomb(STREAM)),
        Arguments.of("object stream of arrays", HostilePdfs.objectStreamOfArrays(500)),
        Arguments.of("predictor row", HostilePdfs.predictorRow(STREAM + 1)),
        Arguments.of("predictor row overflow", HostilePdfs.predictorRow(Integer.MAX_VALUE)),
        Arguments.of("references", HostilePdfs.manyReferences(100)),
        Arguments.of("arrays", HostilePdfs.manyArrays(500)),
        Arguments.of("page content", HostilePdfs.pageContentBomb(STREAM + 1)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("bombs")
  void aBombIsRefusedAsLimitExceeded(String name, byte[] pdf) throws IOException {
    assertThat(refusal(pdf, LIMITS)).isEqualTo(PdfRefusal.LIMIT_EXCEEDED);
  }

  static Stream<Arguments> justBelow() {
    return Stream.of(
        Arguments.of("reference stream", HostilePdfs.referenceStreamBomb(STREAM - 100)),
        Arguments.of("object stream", HostilePdfs.objectStreamBomb(STREAM - 200)),
        Arguments.of("object stream of arrays", HostilePdfs.objectStreamOfArrays(200)),
        Arguments.of("arrays", HostilePdfs.manyArrays(200)),
        Arguments.of("page content", HostilePdfs.pageContentBomb(STREAM)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("justBelow")
  void theSameFileBelowTheLimitOpens(String name, byte[] pdf) throws IOException {
    assertThat(refusal(pdf, LIMITS)).isNull();
  }

  @Test
  void referencesOfZeroWidthAreRefusedBeforeBeingRead() throws IOException {
    assertThat(refusal(HostilePdfs.zeroWidthReferences(5), LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
  }

  @Test
  void decodedBytesOfAllStreamsAreSummed() throws IOException {
    byte[] data = deflate(new byte[0], " ", 17_000);
    assertThat(refusal(streams(2, data), LIMITS)).isNull();
    assertThat(refusal(streams(3, data), LIMITS)).isEqualTo(PdfRefusal.LIMIT_EXCEEDED);
  }

  private static byte[] streams(int count, byte[] data) {
    HostilePdfs.Writer pdf = pdf().body();
    for (int i = 0; i < count; i++) {
      pdf.stream(4 + i, "/Filter/FlateDecode", data);
    }
    return pdf.table();
  }

  /** A bomba também não pode ficar no meio da cadeia, com um último filtro que a encolhe. */
  @Test
  void everyFilterOfTheChainIsMeasured() throws IOException {
    byte[] spaces = deflate(new byte[0], " ", STREAM + 1);
    assertThat(
            refusal(
                pdf().body().stream(4, "/Filter[/FlateDecode/ASCIIHexDecode]", spaces).table(),
                LIMITS))
        .isEqualTo(PdfRefusal.LIMIT_EXCEEDED);
    byte[] few = deflate(new byte[0], " ", 100);
    assertThat(
            refusal(
                pdf().body().stream(4, "/Filter[/FlateDecode/ASCIIHexDecode]", few).table(),
                LIMITS))
        .isNull();
  }

  @Test
  void chainedFiltersAreLimited() throws IOException {
    byte[] four = hexOf(deflate(new byte[0], "", 0));
    String chain = "/ASCIIHexDecode/FlateDecode/ASCII85Decode/RunLengthDecode";
    assertThat(refusal(pdf().body().stream(4, "/Filter[" + chain + "]", four).table(), LIMITS))
        .isNull();
    assertThat(
            refusal(
                pdf().body().stream(4, "/Filter[" + chain + "/LZWDecode]", four).table(), LIMITS))
        .isEqualTo(PdfRefusal.LIMIT_EXCEEDED);
  }

  private static byte[] hexOf(byte[] data) {
    return ascii(HexFormat.of().formatHex(data) + ">");
  }

  @Test
  void aRepeatedFilterIsRefused() throws IOException {
    byte[] twice = deflate(deflate(ascii("x"), "", 0), "", 0);
    assertThat(
            refusal(
                pdf().body().stream(4, "/Filter[/FlateDecode/FlateDecode]", twice).table(), LIMITS))
        .isEqualTo(PdfRefusal.MALFORMED);
  }

  /** Imagem não é decodificada, mas também não esconde outro filtro nem a tabela de referências. */
  @Test
  void imageFiltersAreAcceptedOnlyLastAndNeverInTheStructure() throws IOException {
    byte[] data = ascii("not an image");
    assertThat(refusal(pdf().body().stream(4, "/Filter/DCTDecode", data).table(), LIMITS)).isNull();
    assertThat(
            refusal(
                pdf().body().stream(4, "/Filter[/DCTDecode/FlateDecode]", data).table(), LIMITS))
        .isEqualTo(PdfRefusal.MALFORMED);
    assertThat(
            refusal(pdf().body().references(4, "/W[1 4 2]/Size 5/Filter/DCTDecode", data), LIMITS))
        .isEqualTo(PdfRefusal.MALFORMED);
  }

  @Test
  void indirectObjectsAreLimited() throws IOException {
    assertThat(refusal(objects(20), LIMITS)).isNull();
    assertThat(refusal(objects(21), LIMITS)).isEqualTo(PdfRefusal.LIMIT_EXCEEDED);
  }

  private static byte[] objects(int count) {
    HostilePdfs.Writer pdf = pdf().body();
    for (int i = 4; i <= count; i++) {
      pdf.object(i, "null");
    }
    return pdf.table();
  }

  @Test
  void nestingIsLimited() throws IOException {
    assertThat(refusal(pdf().body().object(4, nested(8)).table(), LIMITS)).isNull();
    assertThat(refusal(pdf().body().object(4, nested(9)).table(), LIMITS))
        .isEqualTo(PdfRefusal.LIMIT_EXCEEDED);
  }

  private static String nested(int depth) {
    return "[".repeat(depth) + "]".repeat(depth);
  }

  /** O tamanho de um fluxo aponta para outro fluxo, cujo tamanho aponta para outro, e assim vai. */
  @Test
  void aChainOfReferencesNeededToReadAnObjectIsLimited() throws IOException {
    HostilePdfs.Writer pdf = pdf().body();
    for (int i = 4; i < 19; i++) {
      pdf.object(i, "<</Length " + (i + 1) + " 0 R>>\nstream\nx\nendstream");
    }
    assertThat(refusal(pdf.object(19, "1").table(), LIMITS)).isEqualTo(PdfRefusal.LIMIT_EXCEEDED);
  }

  @Test
  void pagesAreCountedByWalkingTheTreeAndNotByCount() throws IOException {
    assertThat(refusal(pages(3, 9999), LIMITS)).isNull();
    assertThat(refusal(pages(4, 1), LIMITS)).isEqualTo(PdfRefusal.LIMIT_EXCEEDED);
    assertThat(refusal(pages(0, 1), LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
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

  static Stream<Arguments> brokenTrees() {
    String catalog = "<</Type/Catalog/Pages 2 0 R>>";
    return Stream.of(
        Arguments.of(
            "loop",
            pdf()
                .object(1, catalog)
                .object(2, "<</Type/Pages/Kids[3 0 R]>>")
                .object(3, "<</Type/Pages/Kids[2 0 R]>>")
                .table()),
        Arguments.of(
            "page listed twice",
            pdf()
                .object(1, catalog)
                .object(2, "<</Type/Pages/Kids[3 0 R 3 0 R]>>")
                .object(3, "<</Type/Page/Parent 2 0 R>>")
                .table()),
        Arguments.of(
            "parent is another node",
            pdf()
                .object(1, catalog)
                .object(2, "<</Type/Pages/Kids[3 0 R]>>")
                .object(3, "<</Type/Page/Parent 3 0 R>>")
                .table()),
        Arguments.of(
            "kid is not a dictionary",
            pdf()
                .object(1, catalog)
                .object(2, "<</Type/Pages/Kids[3 0 R]>>")
                .object(3, "7")
                .table()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("brokenTrees")
  void aBrokenPageTreeIsMalformed(String name, byte[] pdf) throws IOException {
    assertThat(refusal(pdf, LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
  }

  @Test
  void aDeepPageTreeIsRefused() throws IOException {
    HostilePdfs.Writer pdf = pdf().object(1, "<</Type/Catalog/Pages 2 0 R>>");
    for (int i = 2; i < 12; i++) {
      pdf.object(i, "<</Type/Pages/Kids[" + (i + 1) + " 0 R]>>");
    }
    assertThat(refusal(pdf.object(12, "<</Type/Page>>").table(), LIMITS))
        .isEqualTo(PdfRefusal.LIMIT_EXCEEDED);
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

  /** O objeto 9 está no corpo e a tabela não o lista; um leitor tolerante o acharia. */
  @Test
  void aReferenceToAnObjectMissingFromTheTableIsRefused() throws IOException {
    for (String header : List.of("9 0 obj", "9 0 obj<<", "9\n0\nobj", "7 9 0 obj", "1 9  0obj")) {
      byte[] hidden = referringTo9().raw(header + " (hidden) endobj\n").table();
      assertThat(refusal(hidden, LIMITS)).as(header).isEqualTo(PdfRefusal.HIDDEN_OBJECT);
    }
  }

  /** Objeto que não existe vale nulo, e objeto fora da tabela sem referência não é alcançado. */
  @Test
  void anUnknownReferenceIsNullAndAnUnusedObjectIsIgnored() throws IOException {
    assertThat(refusal(referringTo9().table(), LIMITS)).isNull();
    for (String other : List.of("19 0 obj", "9 0 object".replace("obj", "ob"), "90 obj", "9 obj")) {
      assertThat(refusal(referringTo9().raw(other + "\n").table(), LIMITS)).as(other).isNull();
    }
    assertThat(refusal(pdf().body().raw("9 0 obj null endobj\n").table(), LIMITS)).isNull();
  }

  private static HostilePdfs.Writer referringTo9() {
    return pdf().body().object(1, "<</Type/Catalog/Pages 2 0 R/Extra [9 0 R]>>");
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
    assertThat(BoundedPdf.retainedNameBytes()).isZero();
    refusal(HostilePdfs.ownNames("b", 5000), LIMITS);
    assertThat(BoundedPdf.retainedNameBytes()).isZero();
    refusal(new byte[0], LIMITS);
    assertThat(BoundedPdf.retainedNameBytes()).isZero();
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
    assertThatIllegalArgumentException().isThrownBy(() -> new PdfLimits(0, 1, 1, 1, 1, 1, 1));
    assertThatIllegalArgumentException().isThrownBy(() -> new PdfLimits(1, 1, 1, 1, 0, 1, 1));
  }
}
