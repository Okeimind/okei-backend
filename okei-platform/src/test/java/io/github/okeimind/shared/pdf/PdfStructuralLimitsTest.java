package io.github.okeimind.shared.pdf;

import static io.github.okeimind.shared.pdf.HostilePdfs.ascii;
import static io.github.okeimind.shared.pdf.HostilePdfs.deflate;
import static io.github.okeimind.shared.pdf.TestPdfs.LIMITS;
import static io.github.okeimind.shared.pdf.TestPdfs.STREAM;
import static io.github.okeimind.shared.pdf.TestPdfs.pdf;
import static io.github.okeimind.shared.pdf.TestPdfs.refusal;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Cada limite, com o arquivo logo acima dele e o logo abaixo. */
@Timeout(60)
class PdfStructuralLimitsTest {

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

  static Stream<Arguments> incoherentReferences() {
    return Stream.of(
        Arguments.of("offset of zero width", "/W[1 0 2]/Size 5"),
        Arguments.of("two widths", "/W[1 4]/Size 5"),
        Arguments.of("negative width", "/W[1 -4 2]/Size 5"),
        Arguments.of("entry wider than 20 bytes", "/W[5 8 8]/Size 5"),
        Arguments.of(
            "widths whose sum does not fit in an int", "/W[1 2000000000 2000000000]/Size 5"),
        Arguments.of("width cut to 32 bits", "/W[1 4294967300 2]/Size 5"),
        Arguments.of("width that is not a number", "/W[1 4 /A]/Size 5"),
        Arguments.of("size cut to 32 bits", "/W[1 4 2]/Size 4294967301"),
        Arguments.of("first number cut to 32 bits", "/W[1 4 2]/Size 5/Index[4294967296 5]"),
        Arguments.of("count cut to 32 bits", "/W[1 4 2]/Size 5/Index[0 4294967301]"),
        Arguments.of("index beyond the size", "/W[1 4 2]/Size 5/Index[0 6]"),
        Arguments.of("negative index", "/W[1 4 2]/Size 5/Index[-1 5]"),
        Arguments.of("negative count", "/W[1 4 2]/Size 5/Index[0 -5]"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("incoherentReferences")
  void referencesThatDoNotAddUpAreMalformed(String name, String entries) throws IOException {
    HostilePdfs.Writer pdf = pdf().body();
    assertThat(refusal(pdf.references(4, entries, pdf.rows(4, Map.of())), LIMITS))
        .isEqualTo(PdfRefusal.MALFORMED);
  }

  /** O PDFBox também recusa essa largura, mas depois: o motivo seria outro, o da quantidade. */
  @Test
  void anEntryTooWideIsMalformedBeforeTheEntriesAreCounted() throws IOException {
    for (String widths : new String[] {"[4 8 8]", "[8 8 8]"}) {
      byte[] pdf =
          pdf().body().references(4, "/W" + widths + "/Index[0 9000]/Size 9000", new byte[24]);
      assertThat(refusal(pdf, LIMITS))
          .as(widths)
          .isEqualTo(widths.equals("[8 8 8]") ? PdfRefusal.MALFORMED : PdfRefusal.LIMIT_EXCEEDED);
    }
  }

  /** Com todas as entradas livres, só a largura recusa: os objetos estão na revisão antiga. */
  @Test
  void aZeroWidthOffsetIsMalformedEvenWhenEveryEntryIsFree() throws IOException {
    for (int width : new int[] {0, 1}) {
      HostilePdfs.Writer pdf = pdf().body();
      int previous = pdf.size();
      pdf.tableInStream();
      String entries = "/W[1 %d 1]/Index[9 1]/Size 10/Prev %d".formatted(width, previous);
      assertThat(refusal(pdf.references(5, entries, new byte[width + 2]), LIMITS))
          .as("width %d", width)
          .isEqualTo(width == 0 ? PdfRefusal.MALFORMED : null);
    }
  }

  /** Com todas as entradas presentes, só a conta do {@code /Index} com o {@code /Size} recusa. */
  @Test
  void anEntryBeyondTheSizeIsMalformedEvenWhenItIsThere() throws IOException {
    for (int size : new int[] {5, 6}) {
      HostilePdfs.Writer pdf = pdf().body();
      byte[] rows = HostilePdfs.concat(pdf.rows(4, Map.of()), new byte[7]);
      assertThat(refusal(pdf.references(4, "/W[1 4 2]/Size " + size + "/Index[0 6]", rows), LIMITS))
          .as("size %d", size)
          .isEqualTo(size == 5 ? PdfRefusal.MALFORMED : null);
    }
  }

  /** Com o limite de objetos frouxo, vale o tamanho do arquivo: cada entrada ocupa algum byte. */
  @Test
  void moreReferencesThanBytesInTheFileAreRefused() throws IOException {
    PdfLimits loose = new PdfLimits(3, 1_000_000, 1_000_000, 1L << 30, 1 << 20, 1 << 20, 4, 8);
    assertThat(refusal(HostilePdfs.manyReferences(100), loose))
        .isNotEqualTo(PdfRefusal.LIMIT_EXCEEDED);
    assertThat(refusal(HostilePdfs.manyReferences(50_000), loose))
        .isEqualTo(PdfRefusal.LIMIT_EXCEEDED);
  }

  @Test
  void anObjectStreamWhoseNumbersDoNotFitTheFileIsMalformed() throws IOException {
    for (String entries :
        List.of(
            "/N 99999/First 4",
            "/N -1/First 4",
            "/N 1/First -4",
            "/N 1",
            "/N 4294967297/First 4",
            "/N 1/First 4294967300")) {
      HostilePdfs.Writer pdf = pdf().body().stream(5, "/Type/ObjStm" + entries, ascii("6 0 [1]"));
      byte[] rows = pdf.rows(7, Map.of(6, new int[] {5, 0}));
      assertThat(refusal(pdf.references(7, "/W[1 4 2]/Size 8", rows), LIMITS))
          .as(entries)
          .isEqualTo(PdfRefusal.MALFORMED);
    }
  }

  @Test
  void referencesOfZeroWidthAreRefusedBeforeBeingRead() throws IOException {
    assertThat(refusal(HostilePdfs.zeroWidthReferences(5), LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
  }

  /** Sem conteúdo, nem a saída nem a memória, que aqui sobra, recusariam a linha do preditor. */
  @Test
  void aPredictorRowLongerThanAStreamMayBeIsRefused() throws IOException {
    PdfLimits narrow = new PdfLimits(3, 40, 2_000, 1 << 20, 1_000, 50_000, 4, 8);
    byte[] empty = HostilePdfs.deflate(new byte[0], " ", 0);
    for (int columns : new int[] {1_000, 1_001}) {
      String entries = "/Filter/FlateDecode/DecodeParms<</Predictor 12/Columns " + columns + ">>";
      assertThat(refusal(pdf().body().stream(4, entries, empty).table(), narrow))
          .as("columns %d", columns)
          .isEqualTo(columns > 1_000 ? PdfRefusal.LIMIT_EXCEEDED : null);
    }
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

  /** Em qualquer ponto da leitura, o limite sai como limite, inclusive no meio da tabela. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void theLimitIsTheReasonWhereverItIsReached(boolean inStream) throws IOException {
    HostilePdfs.Writer writer = new HostilePdfs.Writer().body();
    byte[] content = inStream ? writer.tableInStream() : writer.table();
    int refused = 0;
    PdfRefusal refusal;
    do {
      PdfLimits limits =
          new PdfLimits(
              LIMITS.pages(),
              LIMITS.objects(),
              refused + 1,
              LIMITS.memory(),
              LIMITS.streamBytes(),
              LIMITS.totalBytes(),
              LIMITS.filters(),
              LIMITS.depth());
      refusal = refusal(content, limits);
      assertThat(refusal).as("%d values", refused + 1).isIn(PdfRefusal.LIMIT_EXCEEDED, null);
      refused++;
    } while (refusal != null);
    assertThat(refused).isGreaterThan(10);
  }
}
