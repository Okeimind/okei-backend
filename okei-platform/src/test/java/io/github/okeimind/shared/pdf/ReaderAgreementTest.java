package io.github.okeimind.shared.pdf;

import static io.github.okeimind.shared.pdf.HostilePdfs.ascii;
import static io.github.okeimind.shared.pdf.TestPdfs.LIMITS;
import static io.github.okeimind.shared.pdf.TestPdfs.open;
import static io.github.okeimind.shared.pdf.TestPdfs.refusal;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.apache.pdfbox.text.PDFTextStripper;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Arquivos que mostram uma página num leitor e outra em outro. Todo arquivo tem duas versões da
 * página: a antiga diz 900 e a nova, 100. Em {@link #tables} e {@link #pages}, a que diz 900 é uma
 * isca: está no corpo, e nenhuma tabela a cita. Cada caso traz o que três leitores mostraram quando
 * o arquivo foi medido. O que a porta aceita mostra o mesmo nos quatro.
 */
@Timeout(20)
class ReaderAgreementTest {

  private static final String OLD = "900";
  private static final String NEW = "100";
  private static final String NONE = "";
  private static final String UNOPENED = "-";

  /** Onde fica a página nova. */
  private enum Place {
    BODY,
    OBJECT_STREAM
  }

  /** O que a tabela em texto do arquivo híbrido diz do número da página. */
  private enum Mention {
    SILENT,
    FREE,
    OLD_PAGE
  }

  /** O que cada leitor mostra. Vazio é documento sem página, e nulo na porta é recusa. */
  record Reading(@Nullable String gate, String qpdf, String poppler, String system) {}

  record Case(String name, byte[] file, Reading reading) {
    @Override
    public String toString() {
      return name;
    }
  }

  static Stream<Case> files() {
    List<Case> files = new ArrayList<>();
    fieldsOfARow(files);
    chains(files);
    hybrids(files);
    tables(files);
    trailers(files);
    trees(files);
    pages(files);
    return files.stream();
  }

  /** Um campo da entrada que o PDFBox corta, lê com sinal ou que outro leitor não aceita. */
  private static void fieldsOfARow(List<Case> files) {
    BigInteger[] packed = {big(2), big(8), big(0)};
    Reading same = new Reading(NEW, NEW, NEW, NEW);
    files.add(row("packed", new int[] {1, 4, 2}, packed, same));
    files.add(row("fields of 4, 8 and 8 bytes", new int[] {4, 8, 8}, packed, same));
    Reading tooWide = new Reading(null, OLD, NEW, UNOPENED);
    files.add(row("type of 9 bytes", new int[] {9, 4, 2}, packed, tooWide));
    files.add(row("stream of 9 bytes", new int[] {1, 9, 2}, packed, tooWide));
    files.add(row("index of 9 bytes", new int[] {1, 4, 9}, packed, tooWide));
    files.add(
        row(
            "index cut to 32 bits",
            new int[] {1, 4, 5},
            new BigInteger[] {big(2), big(8), big(1L << 32)},
            new Reading(null, OLD, NEW, NEW)));
    files.add(
        row(
            "negative position read as a stream",
            new int[] {1, 8, 2},
            new BigInteger[] {big(1), BigInteger.ONE.shiftLeft(64).subtract(big(8)), big(0)},
            new Reading(null, NONE, NEW, UNOPENED)));
    files.add(
        row(
            "unknown type read as packed",
            new int[] {1, 4, 2},
            new BigInteger[] {big(3), big(8), big(0)},
            new Reading(null, OLD, NEW, UNOPENED)));
  }

  private static Case row(String name, int[] widths, BigInteger[] page, Reading reading) {
    Document pdf = new Document().oldPage();
    int previous = pdf.streamTable(7);
    pdf.newPage(Place.OBJECT_STREAM);
    pdf.widths = widths;
    pdf.streamRevision(9, page, previous);
    return new Case(name, pdf.end(), reading);
  }

  /** A tabela nova, em fluxo, sobre a antiga, em texto ou em fluxo. E o contrário. */
  private static void chains(List<Case> files) {
    for (Place place : Place.values()) {
      Document overText = new Document().oldPage();
      int text = overText.textTable();
      overText.newPage(place);
      overText.streamRevision(9, overText.newRow(place), text);
      String system = place == Place.OBJECT_STREAM ? OLD : NEW;
      files.add(
          new Case(
              "stream over text, page in " + place,
              overText.end(),
              new Reading(null, NEW, NEW, system)));

      Document overStream = new Document().oldPage();
      int stream = overStream.streamTable(7);
      overStream.newPage(place);
      overStream.streamRevision(9, overStream.newRow(place), stream);
      files.add(
          new Case(
              "stream over stream, page in " + place,
              overStream.end(),
              new Reading(NEW, NEW, NEW, NEW)));
    }
    Document pdf = new Document().oldPage();
    int stream = pdf.streamTable(7);
    pdf.newPage(Place.BODY);
    pdf.textRevision(Map.of(3, pdf.at(3), 8, pdf.at(8)), "/Prev " + stream);
    files.add(new Case("text over stream", pdf.end(), new Reading(NEW, NEW, NEW, NEW)));
  }

  /** A tabela em texto com {@code /XRefStm}: a em fluxo, da mesma seção, define a página nova. */
  private static void hybrids(List<Case> files) {
    for (boolean overStream : new boolean[] {false, true}) {
      for (Mention mention : Mention.values()) {
        for (Place place : Place.values()) {
          files.add(
              new Case(
                  "hybrid over %s, %s, page in %s"
                      .formatted(overStream ? "stream" : "text", mention, place),
                  hybrid(overStream, mention, place),
                  hybridReading(overStream, mention, place)));
        }
      }
    }
    files.add(
        new Case(
            "hybrid with an empty text section",
            emptySection().end(),
            new Reading(NEW, NEW, NEW, NEW)));
    Document edited = emptySection();
    int previous = edited.lastTable();
    edited.object(3, Document.page(4));
    edited.textRevision(Map.of(3, edited.at(3)), "/Prev " + previous);
    files.add(new Case("text over a hybrid", edited.end(), new Reading(OLD, OLD, OLD, OLD)));
    files.add(
        new Case(
            "hybrid of one revision, page free in the text",
            oneRevision(),
            new Reading(null, NONE, NEW, NEW)));
  }

  /** A escrita da tabela em texto e do fim do arquivo. */
  private static void tables(List<Case> files) {
    Reading same = new Reading(NEW, NEW, NEW, NEW);
    Reading systemRebuilds = new Reading(null, NEW, NEW, OLD);
    files.add(decoy("decoy", text -> text, same));
    files.add(decoy("entries of 19 bytes", text -> text.replace(" \n", "\n"), same));
    files.add(
        decoy(
            "entries of 21 bytes",
            text -> text.replace(" \n", " \r\n"),
            new Reading(null, OLD, NEW, NEW)));
    files.add(decoy("space after the header", text -> text.replace("0 7\n", "0 7 \n"), same));
    files.add(
        decoy(
            "null byte after the header",
            text -> text.replace("0 7\n", "0 7\0\n"),
            new Reading(null, OLD, NEW, NEW)));
    files.add(decoy("line before trailer", text -> text.replace("trailer", "\ntrailer"), same));
    files.add(
        decoy(
            "comment before trailer",
            text -> text.replace("trailer", "%c\ntrailer"),
            systemRebuilds));
    files.add(
        decoy(
            "comment before startxref",
            text -> text.replace("startxref", "%Update 62\nstartxref"),
            same));
    files.add(decoy("511 blanks more", text -> text + " \t\r\n\f\0 ".repeat(73), same));
    files.add(
        decoy(
            "startxref after the dictionary",
            text -> text.replace("\nstartxref", "startxref"),
            systemRebuilds));
    files.add(
        decoy(
            "startxref after a form feed",
            text -> text.replace("\nstartxref", "\fstartxref"),
            systemRebuilds));
  }

  /** As chaves do {@code trailer} que levam à página. */
  private static void trailers(List<Case> files) {
    Reading rebuilt = new Reading(null, OLD, NEW, UNOPENED);
    files.add(decoy("trailer without /Size", text -> text.replace("/Size 7", ""), rebuilt));
    files.add(
        decoy("/Size as a reference", text -> text.replace("/Size 7", "/Size 5 0 R"), rebuilt));
    files.add(
        decoy(
            "/Prev at zero",
            text -> text.replace("/Size 7", "/Size 7/Prev 0"),
            new Reading(null, NEW, NEW, OLD)));
    files.add(
        decoy(
            "/Prev as a reference",
            text -> text.replace("/Size 7", "/Size 7/Prev 5 0 R"),
            new Reading(null, OLD, NEW, NEW)));
  }

  /**
   * A árvore de páginas com uma chave trocada por outra do mesmo tamanho, que não quer dizer nada.
   */
  private static void trees(List<Case> files) {
    Reading unseen = new Reading(null, NONE, NONE, UNOPENED);
    files.add(tree("tree without /Count", "/Count", "/Cxxxx", unseen));
    Reading unopened = new Reading(null, NEW, NEW, UNOPENED);
    files.add(tree("page without /Parent", "/Parent", "/Pxxxxx", unopened));
    files.add(
        tree("page without /Type", "/Type/Page/", "/Txxx/Page/", new Reading(null, NEW, NEW, NEW)));
  }

  private static Case tree(String name, String key, String other, Reading reading) {
    Case decoy = decoy("decoy", text -> text, reading);
    String text = new String(decoy.file(), StandardCharsets.ISO_8859_1);
    assertThat(text).contains(key);
    return new Case(name, ascii(text.replace(key, other)), reading);
  }

  /** O dicionário da página, no corpo e num fluxo de objetos. */
  private static void pages(List<Case> files) {
    String page = Document.page(5);
    files.add(page("page in an object stream", true, page, new Reading(NEW, NEW, NEW, NEW)));
    for (boolean packed : new boolean[] {false, true}) {
      String where = packed ? " in an object stream" : "";
      files.add(
          page(
              "bytes above 0x7F in names" + where,
              packed,
              page.replace("/Contents", "/A\u0080 1/A\u00c3\u00a9 2/A\u00e9 3/A\u00ff 4/Contents"),
              new Reading(NEW, NEW, NEW, NEW)));
      files.add(
          page(
              "dictionary closed by one sign" + where,
              packed,
              page.substring(0, page.length() - 1),
              new Reading(null, NONE, packed ? NEW : OLD, UNOPENED)));
      files.add(
          page(
              "key without a value" + where,
              packed,
              page.replace("/Contents", "/X>>").replace(" 5 0 R>>", ""),
              new Reading(null, NONE, packed ? NONE : OLD, UNOPENED)));
      files.add(
          page(
              "value without a key" + where,
              packed,
              page.replace("/Contents", "7/Contents"),
              new Reading(null, NEW, NEW, UNOPENED)));
    }
  }

  private static Case decoy(String name, UnaryOperator<String> change, Reading reading) {
    Document pdf = new Document().object(3, Document.page(5));
    pdf.writer.raw("3 0 obj\n" + Document.page(4) + "\nendobj\n");
    int table = pdf.textTable();
    String text = new String(pdf.end(), StandardCharsets.ISO_8859_1);
    String tail = change.apply(text.substring(table));
    assertThat(tail.equals(text.substring(table))).as(name).isEqualTo(name.equals("decoy"));
    return new Case(name, ascii(text.substring(0, table) + tail), reading);
  }

  private static Case page(String name, boolean packed, String page, Reading reading) {
    Document pdf = new Document();
    if (packed) {
      pdf.offsets.put(8, pdf.writer.size());
      pdf.writer.stream(8, "/Type/ObjStm/N 1/First 4", ascii("3 0 " + page));
    } else {
      pdf.object(3, page);
    }
    pdf.writer.raw("3 0 obj\n" + Document.page(4) + "\nendobj\n");
    if (packed) {
      int position = pdf.writer.size();
      BigInteger[][] rows = new BigInteger[10][];
      for (int number = 0; number < rows.length; number++) {
        rows[number] = new BigInteger[] {big(1), big(pdf.offsets.getOrDefault(number, 0)), big(0)};
      }
      for (int number : new int[] {0, 7}) {
        rows[number][0] = big(0);
      }
      rows[3] = new BigInteger[] {big(2), big(8), big(0)};
      rows[9][1] = big(position);
      pdf.table(9, "", rows);
      pdf.closed(position);
    } else {
      pdf.textTable();
    }
    return new Case(name, pdf.end(), reading);
  }

  private static byte[] hybrid(boolean overStream, Mention mention, Place place) {
    Document pdf = new Document().oldPage();
    int oldPage = pdf.at(3);
    int previous = overStream ? pdf.streamTable(7) : pdf.textTable();
    pdf.newPage(place);
    int stream = pdf.table(9, "/Index[3 1]", pdf.newRow(place));
    Map<Integer, Integer> listed = new HashMap<>(Map.of(8, pdf.at(8), 9, stream));
    switch (mention) {
      case FREE -> listed.put(3, 0);
      case OLD_PAGE -> listed.put(3, oldPage);
      case SILENT -> {}
    }
    pdf.textRevision(listed, "/XRefStm " + stream + "/Prev " + previous);
    return pdf.end();
  }

  private static Reading hybridReading(boolean overStream, Mention mention, Place place) {
    boolean packed = place == Place.OBJECT_STREAM;
    return switch (mention) {
      case SILENT ->
          new Reading(overStream ? null : NEW, NEW, NEW, overStream && packed ? OLD : NEW);
      case FREE -> new Reading(null, NONE, NEW, overStream && packed ? OLD : NEW);
      case OLD_PAGE -> new Reading(null, OLD, OLD, overStream && !packed ? NEW : OLD);
    };
  }

  /**
   * O corpo com a tabela em texto dele, que marca a página como livre, e depois uma seção só com o
   * {@code /XRefStm}.
   */
  private static Document emptySection() {
    Document pdf = new Document();
    pdf.newPage(Place.OBJECT_STREAM);
    int stream = pdf.table(9, "/Index[3 1]", pdf.newRow(Place.OBJECT_STREAM));
    int body = pdf.textTable();
    pdf.textRevision(Map.of(), "/XRefStm " + stream + "/Prev " + body);
    return pdf;
  }

  private static byte[] oneRevision() {
    Document pdf = new Document();
    pdf.newPage(Place.OBJECT_STREAM);
    int stream = pdf.table(9, "/Index[3 1]", pdf.newRow(Place.OBJECT_STREAM));
    pdf.writer.trailer("/XRefStm " + stream);
    pdf.textTable();
    return pdf.end();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("files")
  void theGateShowsWhatTheDeclaredTableSays(Case one) throws IOException {
    String expected = one.reading().gate();
    if (expected == null) {
      assertThat(refusal(one.file(), LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
      return;
    }
    try (BoundedPdf opened = open(one.file(), LIMITS)) {
      assertThat(new PDFTextStripper().getText(opened.document())).contains("VALOR " + expected);
    }
  }

  /** O caso novo que a porta aceita entra com a medida dos três leitores, e eles concordam. */
  @Test
  void whatTheGateAcceptsIsTheSameInEveryReader() {
    assertThat(files().map(Case::reading).filter(reading -> reading.gate() != null))
        .hasSizeGreaterThan(5)
        .allSatisfy(reading ->
            assertThat(List.of(reading.qpdf(), reading.poppler(), reading.system()))
                .containsOnly(reading.gate()));
  }

  private static BigInteger big(long value) {
    return BigInteger.valueOf(value);
  }

  /** Escreve o corpo e as tabelas. Guarda onde está a versão mais nova de cada objeto. */
  private static final class Document {

    private final HostilePdfs.Writer writer = new HostilePdfs.Writer();
    private final Map<Integer, Integer> offsets = new HashMap<>();
    private int lastTable;
    private int[] widths = {1, 4, 2};

    Document() {
      object(1, "<</Type/Catalog/Pages 2 0 R>>");
      object(2, "<</Type/Pages/Kids[3 0 R]/Count 1>>");
      content(4, OLD);
      content(5, NEW);
      object(6, "<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>");
    }

    private void content(int number, String value) {
      offsets.put(number, writer.size());
      writer.stream(number, "", ascii("BT /F 20 Tf 40 200 Td (VALOR " + value + ") Tj ET"));
    }

    static String page(int content) {
      return "<</Type/Page/Parent 2 0 R/MediaBox[0 0 300 300]/Resources<</Font<</F 6 0 R>>>>"
          + "/Contents "
          + content
          + " 0 R>>";
    }

    Document oldPage() {
      return object(3, page(4));
    }

    Document object(int number, String content) {
      offsets.put(number, writer.size());
      writer.object(number, content);
      return this;
    }

    int at(int number) {
      return offsets.get(number);
    }

    int lastTable() {
      return lastTable;
    }

    /** O fluxo 8 leva a página nova ou, com ela no corpo, um objeto qualquer. */
    void newPage(Place place) {
      boolean packed = place == Place.OBJECT_STREAM;
      String inside = packed ? "3 0 " + page(5) : "12 0 <<>>";
      if (!packed) {
        object(3, page(5));
      }
      offsets.put(8, writer.size());
      writer.stream(8, "/Type/ObjStm/N 1/First " + (packed ? 4 : 5), ascii(inside));
    }

    BigInteger[] newRow(Place place) {
      return place == Place.OBJECT_STREAM
          ? new BigInteger[] {big(2), big(8), big(0)}
          : new BigInteger[] {big(1), big(at(3)), big(0)};
    }

    /** A tabela em texto do que já foi escrito. O número sem objeto no corpo fica livre. */
    int textTable() {
      lastTable = writer.size();
      writer.table();
      return lastTable;
    }

    /** A tabela em fluxo do que já foi escrito. */
    int streamTable(int self) {
      int position = writer.size();
      BigInteger[][] rows = new BigInteger[self + 1][];
      rows[0] = new BigInteger[] {big(0), big(0), big(0)};
      for (int number = 1; number < self; number++) {
        rows[number] = new BigInteger[] {big(1), big(at(number)), big(0)};
      }
      rows[self] = new BigInteger[] {big(1), big(position), big(0)};
      table(self, "", rows);
      return closed(position);
    }

    void streamRevision(int self, BigInteger[] page, int previous) {
      int position = writer.size();
      table(
          self,
          "/Index[3 1 8 2]/Prev " + previous,
          page,
          new BigInteger[] {big(1), big(at(8)), big(0)},
          new BigInteger[] {big(1), big(position), big(0)});
      closed(position);
    }

    int table(int self, String entries, BigInteger[]... rows) {
      ByteArrayOutputStream data = new ByteArrayOutputStream();
      for (BigInteger[] row : rows) {
        for (int field = 0; field < widths.length; field++) {
          write(data, row[field], widths[field]);
        }
      }
      int position = writer.size();
      offsets.put(self, position);
      writer.stream(
          self,
          "/Type/XRef/Root 1 0 R/W[%d %d %d]/Size %d"
                  .formatted(widths[0], widths[1], widths[2], self + 1)
              + entries,
          data.toByteArray());
      return position;
    }

    private static void write(ByteArrayOutputStream data, BigInteger value, int width) {
      for (int i = width - 1; i >= 0; i--) {
        data.write(value.shiftRight(8 * i).intValue());
      }
    }

    /** Uma seção em texto só com estes números. A posição zero o marca como livre. */
    void textRevision(Map<Integer, Integer> listed, String entries) {
      int position = writer.size();
      writer.raw(listed.isEmpty() ? "xref\n0 0\n" : "xref\n");
      listed.keySet().stream()
          .sorted()
          .forEach(number -> {
            int offset = listed.get(number);
            String row = offset == 0 ? "%010d 00000 f \n" : "%010d 00000 n \n";
            writer.raw(number + " 1\n" + row.formatted(offset));
          });
      writer.raw("trailer\n<</Size 10/Root 1 0 R" + entries + ">>\n");
      closed(position);
    }

    private int closed(int table) {
      writer.raw("startxref\n" + table + "\n%%EOF\n");
      lastTable = table;
      return table;
    }

    byte[] end() {
      return writer.bytes();
    }
  }
}
