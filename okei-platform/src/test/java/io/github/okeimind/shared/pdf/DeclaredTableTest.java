package io.github.okeimind.shared.pdf;

import static io.github.okeimind.shared.pdf.HostilePdfs.ascii;
import static io.github.okeimind.shared.pdf.TestPdfs.LIMITS;
import static io.github.okeimind.shared.pdf.TestPdfs.open;
import static io.github.okeimind.shared.pdf.TestPdfs.pdf;
import static io.github.okeimind.shared.pdf.TestPdfs.refusal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSDocument;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObjectKey;
import org.apache.pdfbox.cos.COSString;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdfparser.BaseParser;
import org.apache.pdfbox.pdfparser.COSParser;
import org.apache.pdfbox.pdfparser.XrefTrailerResolver;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * O que o PDFBox entrega é o que a tabela do arquivo declara. Cada caso é um número que ele lê de
 * outro jeito e que mostraria aqui um objeto diferente do que outro leitor mostra.
 */
@Timeout(20)
class DeclaredTableTest {

  private static final int PACKED = 6;
  private static final BigInteger WRAP = BigInteger.ONE.shiftLeft(64);
  private static final long CUT = 1L << 32;

  /** Uma entrada da tabela nova para o objeto 4, a partir da posição dele no corpo. */
  private interface Entry {
    BigInteger[] at(long position);
  }

  private static Entry entry(long type, long second, long third) {
    return position ->
        new BigInteger[] {
          BigInteger.valueOf(type), BigInteger.valueOf(second), BigInteger.valueOf(third)
        };
  }

  private static BigInteger[] row(long type, BigInteger second, long third) {
    return new BigInteger[] {BigInteger.valueOf(type), second, BigInteger.valueOf(third)};
  }

  /**
   * O objeto 4 vale {@code old} na primeira revisão. A segunda o repete no corpo com {@code new} e
   * no fluxo de objetos 6 com {@code packed}, e a entrada escolhe um deles.
   */
  private static byte[] revised(Entry entry) {
    HostilePdfs.Writer pdf =
        pdf()
            .object(1, "<</Type/Catalog/Pages 2 0 R/Extra 4 0 R>>")
            .object(2, "<</Type/Pages/Kids[3 0 R]/Count 1>>")
            .object(3, "<</Type/Page/Parent 2 0 R>>")
            .object(4, "(old)");
    int previous = pdf.size();
    pdf.tableInStream();
    int container = pdf.size();
    pdf.stream(PACKED, "/Type/ObjStm/N 1/First 4", ascii("4 0 (packed)"));
    int position = pdf.size();
    pdf.raw("4 0 obj\n(new)\nendobj\n");
    ByteArrayOutputStream rows = new ByteArrayOutputStream();
    for (BigInteger[] row :
        new BigInteger[][] {entry.at(position), row(1, BigInteger.valueOf(container), 0)}) {
      rows.writeBytes(bytes(row[0], 5));
      rows.writeBytes(bytes(row[1], 8));
      rows.writeBytes(bytes(row[2], 5));
    }
    return pdf.references(
        7, "/W[5 8 5]/Index[4 1 6 1]/Size 8/Prev " + previous, rows.toByteArray());
  }

  private static byte[] bytes(BigInteger value, int width) {
    byte[] bytes = new byte[width];
    BigInteger left = value;
    for (int i = width - 1; i >= 0; i--) {
      bytes[i] = left.byteValue();
      left = left.shiftRight(8);
    }
    return bytes;
  }

  private static String shown(byte[] file) throws IOException {
    try (BoundedPdf opened = open(file, LIMITS)) {
      COSDictionary catalog = opened.document().getDocumentCatalog().getCOSObject();
      return catalog.getDictionaryObject(COSName.getPDFName("Extra")) instanceof COSString text
          ? text.getString()
          : "null";
    }
  }

  @Test
  void aWellFormedEntryShowsTheObjectItDeclares() throws IOException {
    byte[] inTheBody = revised(position -> row(1, BigInteger.valueOf(position), 0));
    byte[] packed = revised(entry(2, PACKED, 0));

    assertThat(refusal(inTheBody, LIMITS)).isNull();
    assertThat(refusal(packed, LIMITS)).isNull();
    assertThat(shown(inTheBody)).isEqualTo("new");
    assertThat(shown(packed)).isEqualTo("packed");
  }

  static Stream<Arguments> cut() {
    BigInteger stream = BigInteger.valueOf(PACKED);
    return Stream.of(
        Arguments.of("type cut to free", entry(CUT, PACKED, 0)),
        Arguments.of("type cut to packed", entry(CUT + 2, PACKED, 0)),
        Arguments.of("unknown type read as packed", entry(3, PACKED, 0)),
        Arguments.of("another unknown type", entry(255, PACKED, 0)),
        Arguments.of(
            "position read as a stream", (Entry) position -> row(1, WRAP.subtract(stream), 0)),
        Arguments.of(
            "stream read as a position",
            (Entry) at -> row(2, WRAP.subtract(BigInteger.valueOf(at)), 0)),
        Arguments.of("generation cut", (Entry) at -> row(1, BigInteger.valueOf(at), CUT)),
        Arguments.of(
            "generation of six digits", (Entry) at -> row(1, BigInteger.valueOf(at), 65_536)),
        Arguments.of("position zero", entry(1, 0, 0)),
        Arguments.of("index cut", entry(2, PACKED, CUT)),
        Arguments.of("index of no object", entry(2, PACKED, 1)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cut")
  void anEntryTheLibraryReadsDifferentlyIsMalformed(String name, Entry entry) throws IOException {
    assertThat(refusal(revised(entry), LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
  }

  /** O PDFBox guarda, para o número redefinido, o índice da revisão antiga. */
  @Test
  void theIndexIsTheOneOfTheNewestRevision() throws IOException {
    HostilePdfs.Writer pdf = pdf().body();
    int first = pdf.size();
    pdf.stream(5, "/Type/ObjStm/N 2/First 8", ascii("8 0 4 4 (a) (old)"));
    int previous = pdf.size();
    pdf.references(
        6,
        "/W[1 4 2]/Index[0 7]/Size 9",
        rows(
            new int[] {0, 0, 0},
            offsets(pdf, 1),
            offsets(pdf, 2),
            offsets(pdf, 3),
            new int[] {2, 5, 1},
            new int[] {1, first, 0},
            new int[] {1, previous, 0}));
    int second = pdf.size();
    pdf.stream(7, "/Type/ObjStm/N 1/First 4", ascii("4 0 (new)"));
    byte[] file =
        pdf.references(
            8,
            "/W[1 4 2]/Index[4 1 7 1]/Size 9/Prev " + previous,
            rows(new int[] {2, 7, 0}, new int[] {1, second, 0}));
    assertThat(refusal(file, LIMITS)).isNull();
  }

  private static int[] offsets(HostilePdfs.Writer pdf, int number) {
    String text = new String(pdf.bytes(), StandardCharsets.ISO_8859_1);
    return new int[] {1, text.indexOf("\n" + number + " 0 obj") + 1, 0};
  }

  private static byte[] rows(int[]... entries) {
    ByteBuffer rows = ByteBuffer.allocate(7 * entries.length);
    for (int[] entry : entries) {
      rows.put((byte) entry[0]).putInt(entry[1]).putShort((short) entry[2]);
    }
    return rows.array();
  }

  /** Há leitor que abandona a tabela em fluxo e mostra a revisão antiga. O contrário é aceito. */
  @Test
  void aStreamTableIsNotFollowedByATextTable() throws IOException {
    for (boolean textFirst : new boolean[] {true, false}) {
      HostilePdfs.Writer pdf = pdf().body().object(4, "<<>>");
      int previous = pdf.size();
      byte[] file;
      if (textFirst) {
        pdf.table();
        file =
            pdf.references(
                5,
                "/W[1 4 2]/Index[5 1]/Size 6/Prev " + previous,
                rows(new int[] {1, pdf.size(), 0}));
      } else {
        pdf.tableInStream();
        int start = pdf.size();
        pdf.raw("xref\n0 0\ntrailer\n<</Size 6/Root 1 0 R/Prev " + previous + ">>\n");
        file = pdf.raw("startxref\n" + start + "\n%%EOF\n").bytes();
      }
      assertThat(refusal(file, LIMITS))
          .as("text first: " + textFirst)
          .isEqualTo(textFirst ? PdfRefusal.MALFORMED : null);
    }
  }

  /** Sem a raiz na última revisão, o PDFBox usa a de uma revisão antiga. */
  @Test
  void theRootComesFromTheLastRevision() throws IOException {
    byte[] file = pdf().body().object(4, "<<>>").update(4, "<</New true>>");
    assertThat(refusal(file, LIMITS)).isNull();

    String text = new String(file, StandardCharsets.ISO_8859_1);
    int last = text.lastIndexOf("/Root 1 0 R");
    byte[] rootless = ascii(text.substring(0, last) + "           " + text.substring(last + 11));
    assertThat(refusal(rootless, LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
  }

  /** Na tabela em texto, há gerador que dá a posição zero ao número sem uso. */
  @Test
  void aTextEntryInPositionZeroIsFree() throws IOException {
    byte[] file = pdf().body().object(4, "<<>>").table();
    String text = new String(file, StandardCharsets.ISO_8859_1);
    int last = text.lastIndexOf(" 00000 n");
    String zero = text.substring(0, last - 10) + "0000000000" + text.substring(last);
    assertThat(refusal(ascii(zero), LIMITS)).isNull();
  }

  /** O mapa final do PDFBox é o que as tabelas declaram, e não só cada entrada na entrega. */
  @Test
  void theFinalTableOfTheLibraryIsTheDeclaredOne() throws Exception {
    COSObjectKey pages = new COSObjectKey(2, 0);
    List<Consumer<Map<COSObjectKey, Long>>> changes =
        List.of(
            table -> table.put(new COSObjectKey(9, 0), 10L),
            table -> table.remove(pages),
            table -> table.computeIfPresent(pages, (key, place) -> place + 1),
            table -> table.put(new COSObjectKey(2, 1), table.remove(pages)));

    assertThat(parsedWith(table -> {})).isNull();
    for (int i = 0; i < changes.size(); i++) {
      assertThat(parsedWith(changes.get(i))).as("change " + i).isEqualTo(PdfRefusal.MALFORMED);
    }
  }

  private static @Nullable PdfRefusal parsedWith(Consumer<Map<COSObjectKey, Long>> change)
      throws Exception {
    BoundedPdfParser parser =
        new BoundedPdfParser(
            new RandomAccessReadBuffer(HostilePdfs.clean()),
            LIMITS,
            IOUtils.createMemoryOnlyStreamCache());
    Field document = BaseParser.class.getDeclaredField("document");
    document.setAccessible(true);
    document.set(
        parser,
        new COSDocument(IOUtils.createMemoryOnlyStreamCache(), parser) {
          @Override
          public void addXRefTable(Map<COSObjectKey, Long> table) {
            Map<COSObjectKey, Long> changed = new HashMap<>(table);
            change.accept(changed);
            super.addXRefTable(changed);
          }
        });
    try {
      parser.parse(false).close();
      return null;
    } catch (PdfRefusedException e) {
      return e.refusal();
    }
  }

  /** O lugar trocado tem outra versão do mesmo objeto, e nada mais no arquivo a recusaria. */
  @Test
  void theFinalTableDoesNotPointToAnotherCopyOfTheObject() throws Exception {
    HostilePdfs.Writer pdf = pdf().body();
    long decoy = pdf.size();
    byte[] file = pdf.raw("4 0 obj\n(decoy)\nendobj\n").object(4, "(shown)").table();
    COSObjectKey key = new COSObjectKey(4, 0);
    for (boolean swapped : new boolean[] {false, true}) {
      BoundedPdfParser parser =
          new BoundedPdfParser(
              new RandomAccessReadBuffer(file), LIMITS, IOUtils.createMemoryOnlyStreamCache());
      Field document = BaseParser.class.getDeclaredField("document");
      document.setAccessible(true);
      document.set(
          parser,
          new COSDocument(IOUtils.createMemoryOnlyStreamCache(), parser) {
            @Override
            public void addXRefTable(Map<COSObjectKey, Long> table) {
              Map<COSObjectKey, Long> changed = new HashMap<>(table);
              changed.computeIfPresent(key, (same, place) -> swapped ? decoy : place);
              super.addXRefTable(changed);
            }
          });
      if (swapped) {
        assertThatThrownBy(() -> parser.parse(false))
            .isInstanceOfSatisfying(
                PdfRefusedException.class,
                refused -> assertThat(refused.refusal()).isEqualTo(PdfRefusal.MALFORMED));
      } else {
        parser.parse(false).close();
      }
    }
  }

  @Test
  void aTextEntryThatIsNotThreeFieldsIsMalformed() throws IOException {
    String text = new String(HostilePdfs.clean(), StandardCharsets.ISO_8859_1);
    for (String entry :
        new String[] {" 00000 0 n", " +0000 n", " 65536 n", "A00000 n", "  0000 n", " 00000  "}) {
      assertThat(refusal(ascii(text.replaceFirst(" 00000 n", entry)), LIMITS))
          .as(entry)
          .isEqualTo(PdfRefusal.MALFORMED);
    }
    for (String entry :
        new String[] {"0A00000000 65535 f", "0000000000 6A535 f", "0000000000 65535 r"}) {
      assertThat(refusal(ascii(text.replaceFirst("0000000000 65535 f", entry)), LIMITS))
          .as(entry)
          .isEqualTo(PdfRefusal.MALFORMED);
    }
  }

  /**
   * O PDFBox para na linha que não entende. O objeto dela não faria falta: nada aponta para ele.
   */
  @Test
  void anUnusedTextEntryIsReadToo() throws IOException {
    byte[] file = pdf().body().object(4, "<<>>").table();
    String text = new String(file, StandardCharsets.ISO_8859_1);
    int last = text.lastIndexOf(" 00000 n");
    assertThat(refusal(file, LIMITS)).isNull();
    for (String entry : new String[] {"A00000 n", " 00000  ", " 00000 N"}) {
      String changed = text.substring(0, last) + entry + text.substring(last + 8);
      assertThat(refusal(ascii(changed), LIMITS)).as(entry).isEqualTo(PdfRefusal.MALFORMED);
    }
  }

  @Test
  void theTextTableHasAsManyEntriesAsItSays() throws IOException {
    String text = new String(HostilePdfs.clean(), StandardCharsets.ISO_8859_1);
    int size = Integer.parseInt(text.replaceFirst("(?s).*xref\n0 (\\d+)\n.*", "$1"));
    for (String count :
        new String[] {"0 " + (size + 1), "0 " + (size - 1), "0 +" + size, "+0 " + size}) {
      assertThat(refusal(ascii(text.replace("xref\n0 " + size, "xref\n" + count)), LIMITS))
          .as(count)
          .isEqualTo(PdfRefusal.MALFORMED);
    }
  }

  /** O que o PDFBox entrega de uma entrada, para trocá-la no caminho. */
  private interface Delivery {
    void to(XrefTrailerResolver resolver, COSObjectKey key, long place);
  }

  /**
   * A entrada antiga de um número redefinido não aparece no mapa final. Só a conferência na entrega
   * vê a que chega trocada ou não chega.
   */
  @Test
  void anOutdatedEntryIsComparedOnDelivery() throws Exception {
    HostilePdfs.Writer pdf = pdf().body().object(4, "(old)").object(5, "(old)");
    int first = pdf.size();
    pdf.table();
    int four = pdf.size();
    pdf.object(4, "(new)");
    int five = pdf.size();
    pdf.object(5, "(new)");
    int start = pdf.size();
    pdf.raw("xref\n4 2\n%010d 00000 n \n%010d 00000 n \n".formatted(four, five));
    pdf.raw("trailer\n<</Size 6/Root 1 0 R/Prev " + first + ">>\n");
    byte[] file = pdf.raw("startxref\n" + start + "\n%%EOF\n").bytes();

    assertThat(delivered(file, XrefTrailerResolver::setXRef)).isNull();
    Delivery otherNumber =
        (to, key, place) ->
            to.setXRef(isOld(key, place, first) ? new COSObjectKey(5, 0) : key, place);
    Delivery otherPlace =
        (to, key, place) -> to.setXRef(key, isOld(key, place, first) ? place + 1 : place);
    Delivery missing =
        (to, key, place) -> {
          if (!isOld(key, place, first)) {
            to.setXRef(key, place);
          }
        };
    for (Delivery changed : List.of(otherNumber, otherPlace, missing)) {
      assertThat(delivered(file, changed)).isEqualTo(PdfRefusal.MALFORMED);
    }
  }

  private static boolean isOld(COSObjectKey key, long place, int table) {
    return key.getNumber() == 4 && place < table;
  }

  @Test
  void theLastEntryOfAnOutdatedStreamTableIsDeliveredToo() throws Exception {
    HostilePdfs.Writer pdf = pdf().body().object(4, "<<>>");
    int first = pdf.size();
    pdf.tableInStream();
    byte[] file =
        pdf.references(
            5, "/W[1 4 2]/Index[5 1]/Size 6/Prev " + first, rows(new int[] {1, pdf.size(), 0}));

    assertThat(delivered(file, XrefTrailerResolver::setXRef)).isNull();
    Delivery missing =
        (to, key, place) -> {
          if (place != first) {
            to.setXRef(key, place);
          }
        };
    assertThat(delivered(file, missing)).isEqualTo(PdfRefusal.MALFORMED);
  }

  private static @Nullable PdfRefusal delivered(byte[] file, Delivery delivery) throws Exception {
    BoundedPdfParser parser =
        new BoundedPdfParser(
            new RandomAccessReadBuffer(file), LIMITS, IOUtils.createMemoryOnlyStreamCache());
    Field field = COSParser.class.getDeclaredField("xrefTrailerResolver");
    field.setAccessible(true);
    field.set(parser, new Rerouted((XrefTrailerResolver) field.get(parser), delivery));
    try {
      parser.parse(false).close();
      return null;
    } catch (PdfRefusedException e) {
      return e.refusal();
    }
  }

  private static final class Rerouted extends XrefTrailerResolver {

    private final XrefTrailerResolver resolver;
    private final Delivery delivery;

    Rerouted(XrefTrailerResolver resolver, Delivery delivery) {
      this.resolver = resolver;
      this.delivery = delivery;
    }

    @Override
    public void setXRef(COSObjectKey key, long place) {
      delivery.to(resolver, key, place);
    }

    @Override
    public void nextXrefObj(long start, XRefType type) {
      resolver.nextXrefObj(start, type);
    }

    @Override
    public void setTrailer(COSDictionary trailer) {
      resolver.setTrailer(trailer);
    }

    @Override
    public COSDictionary getCurrentTrailer() {
      return resolver.getCurrentTrailer();
    }

    @Override
    public void setStartxref(long start) {
      resolver.setStartxref(start);
    }

    @Override
    public COSDictionary getTrailer() {
      return resolver.getTrailer();
    }

    @Override
    public Map<COSObjectKey, Long> getXrefTable() {
      return resolver.getXrefTable();
    }

    @Override
    public XRefType getXrefType() {
      return resolver.getXrefType();
    }
  }

  /**
   * De dois objetos no mesmo lugar, o PDFBox lê um só, e a ação da abertura vira nulo. Uma
   * conferência de conteúdo ativo sobre ele não acharia o JavaScript que outro leitor executa.
   */
  @Test
  void anOpenActionThatTheLibraryLosesIsRefused() throws IOException {
    HostilePdfs.Writer pdf =
        pdf()
            .object(1, "<</Type/Catalog/Pages 2 0 R/OpenAction 6 0 R>>")
            .object(2, "<</Type/Pages/Kids[3 0 R]/Count 1>>")
            .object(3, "<</Type/Page/Parent 2 0 R>>");
    pdf.stream(5, "/Type/ObjStm/N 2/First 8", ascii("6 0 7 0 <</S/JavaScript/JS(app.beep())>>"));
    byte[] file =
        pdf.references(
            8,
            "/W[1 4 2]/Index[0 4 5 4]/Size 9",
            rows(
                new int[] {0, 0, 0},
                offsets(pdf, 1),
                offsets(pdf, 2),
                offsets(pdf, 3),
                offsets(pdf, 5),
                new int[] {2, 5, 0},
                new int[] {2, 5, 1},
                new int[] {1, pdf.size(), 0}));

    try (PDDocument document = Loader.loadPDF(file)) {
      COSDictionary catalog = document.getDocumentCatalog().getCOSObject();
      COSBase other = document.getDocument().getObjectFromPool(new COSObjectKey(7, 0)).getObject();
      assertThat(catalog.getDictionaryObject(COSName.OPEN_ACTION)).isNull();
      assertThat(((COSDictionary) other).getString(COSName.JS)).isEqualTo("app.beep()");
    }
    assertThat(refusal(file, LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
  }
}
