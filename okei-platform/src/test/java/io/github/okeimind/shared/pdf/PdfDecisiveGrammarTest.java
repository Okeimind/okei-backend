package io.github.okeimind.shared.pdf;

import static io.github.okeimind.shared.pdf.HostilePdfs.ascii;
import static io.github.okeimind.shared.pdf.TestPdfs.LIMITS;
import static io.github.okeimind.shared.pdf.TestPdfs.pdf;
import static io.github.okeimind.shared.pdf.TestPdfs.refusal;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A porta não conserta nada no trecho que decide qual objeto se vê, da tabela ao fim do arquivo,
 * nem nos objetos que lê. O {@code ReaderAgreementTest} traz o que outros leitores mostram nas
 * formas que divergem.
 */
@Timeout(20)
class PdfDecisiveGrammarTest {

  /** Troca um trecho da tabela em texto em diante. O corpo, e as posições dele, não mudam. */
  private static void requireTail(PdfRefusal expected, String part, String... others)
      throws IOException {
    String text = new String(HostilePdfs.clean(), StandardCharsets.ISO_8859_1);
    int table = text.indexOf("\nxref\n") + 1;
    String tail = text.substring(table);
    assertThat(refusal(ascii(text), LIMITS)).isNull();
    assertThat(tail).contains(part);
    for (String other : others) {
      byte[] changed = ascii(text.substring(0, table) + tail.replace(part, other));
      assertThat(refusal(changed, LIMITS)).as(part + " -> " + other).isEqualTo(expected);
    }
  }

  private static void accepts(String part, String... others) throws IOException {
    requireTail(null, part, others);
  }

  private static void refuses(String part, String... others) throws IOException {
    requireTail(PdfRefusal.MALFORMED, part, others);
  }

  @Test
  void theHeaderOfATextTableHasOneForm() throws IOException {
    accepts("xref\n0", "xref\r0", "xref\r\n0");
    refuses("xref\n0", "xref \n0", "xref 0", "xref\n\n0", "xref\n%c\n0", "xref\u00000", " xref\n0");
    accepts("0 4\n", "0 4\r", "0 4\r\n", "0 4 \n", "0 4 \r", "0 0\n0 4\n");
    refuses("0 4\n", "0  4\n", "0 4  \n", "0\t4\n", "0 4\t\n", "0 4\u0000\n", "+0 4\n", "0 4\n\n");
    refuses("0 4\n", "0 3\n", "0 5\n", "0 4 0\n", "0 4\n9\n", "0 00000000004\n");
  }

  @Test
  void anEntryHasTwentyBytesOrASingleLineFeed() throws IOException {
    accepts(" \n0", " \r0", "\r\n0", "\n0");
    refuses(" \n0", " \r\n0", "\r0", "  \n0", "\t\n0", "\u0000\n0", "\n\n0", " 0", "0");
    refuses(" n \ntrailer", " n \r\ntrailer", " n\rtrailer", " n trailer");
    refuses(" 65535 f", " 6553A f", " 65535 F", " 65535  ", " 065535 f", " 5535 f", "  65535f");
    refuses("0000000000 6", "000000000 6", "00000000000 6", "A000000000 6", "+000000000 6");
  }

  @Test
  void onlySpacesComeAroundTheWordTrailer() throws IOException {
    accepts("trailer\n", "\ntrailer\n", "\f\ttrailer\r\n", "trailer", "trailer ");
    refuses("trailer\n", "%c\ntrailer\n", "\u0000trailer\n", "trailer%c\n", "trailer\u0000", "x");
  }

  @Test
  void theTrailerIsAClosedDictionary() throws IOException {
    accepts(
        "/Root 1 0 R>>",
        "/Root 1 0 R >>",
        "/Root\n1\n0\nR\f>>",
        "/A[(\\)<) <0a>-1.5 null]/Root 1 0 R>>");
    refuses(
        "/Root 1 0 R>>",
        "/Root 1 0 R>",
        "/Root 1 0 R",
        "/Root 1 0 R>>>",
        "/Root 1 0 R%c\n>>",
        "/Root 1 0 R\u0000>>",
        "/Root 1 0 R/A>>",
        "/Root 1 0 R 7>>");
  }

  /** O dicionário bem escrito também precisa dizer onde está a página. */
  @Test
  void theTrailerKeysThatLeadToThePageAreWrittenInIt() throws IOException {
    accepts("/Size 4", "/Size 0004", "/Size +4", "/Size 3", "/Size 900");
    refuses("/Size 4", "", "/Size 4.0", "/Size null", "/Size 3 0 R", "/Size -4", "/Size[4]");
    refuses(
        "/Size 4",
        "/Size 4/Prev 0",
        "/Size 4/Prev null",
        "/Size 4/Prev -1",
        "/Size 4/Prev 3 0 R",
        "/Size 4/Prev/A");
    refuses("/Root 1 0 R", "/Root<</Type/Catalog/Pages 2 0 R>>", "/Root null", "/Root 1");
  }

  /** O arquivo linearizado tem uma seção sem {@code /Root}, e a última o traz. */
  @Test
  void anOlderSectionMayLackTheRoot() throws IOException {
    String old = new String(pdf().body().table(), StandardCharsets.ISO_8859_1);
    int first = old.indexOf("\nxref\n") + 1;
    String body = old.replace("/Root 1 0 R", "");
    for (String root : new String[] {"/Root 1 0 R", ""}) {
      String table =
          "xref\n0 0\ntrailer\n<</Size 4%s/Prev %d>>\nstartxref\n%d\n%%%%EOF"
              .formatted(root, first, body.length());
      assertThat(refusal(ascii(body + table), LIMITS))
          .as(root)
          .isEqualTo(root.isEmpty() ? PdfRefusal.MALFORMED : null);
    }
  }

  @Test
  void theTableOfAnOldRevisionHasItsSizeToo() throws IOException {
    HostilePdfs.Writer pdf = pdf().body();
    String old = new String(pdf.table(), StandardCharsets.ISO_8859_1);
    int first = old.indexOf("\nxref\n") + 1;
    for (String size : new String[] {"/Size 4", ""}) {
      String body = old.replace("/Size 4", size);
      String table =
          "xref\n0 0\ntrailer\n<</Size 4/Root 1 0 R/Prev %d>>\nstartxref\n%d\n%%%%EOF"
              .formatted(first, body.length());
      assertThat(refusal(ascii(body + table), LIMITS))
          .as(size)
          .isEqualTo(size.isEmpty() ? PdfRefusal.MALFORMED : null);
    }
  }

  /** O comentário só cabe em linhas próprias, com letras, algarismos e espaços. */
  @Test
  void aCommentFitsOnlyBeforeStartxref() throws IOException {
    accepts(">>\nstartxref", ">>\n%End Update 62\nstartxref", ">>\r\n%a\r\n\n%b\rstartxref");
    refuses(
        ">>\nstartxref",
        ">>%c\nstartxref",
        ">>\n %c\nstartxref",
        ">>\n%startxref-9\nstartxref",
        ">>\n%%EOF\nstartxref",
        ">>\n%c\u0000\nstartxref",
        ">>\nx\nstartxref");
  }

  @Test
  void startxrefHasALineOfItsOwn() throws IOException {
    accepts(">>\nstartxref\n", ">> \n\rstartxref\r", ">>\nstartxref\r\n");
    refuses(">>\nstartxref\n", ">>startxref\n", ">>\fstartxref\n", ">>\n startxref\n");
    refuses("startxref\n", "startxref ", "startxref \n", "startxref\n\n", "startxref\u0000\n");
    refuses("startxref\n", "startxref\n%c\n", "startxref\n+", "startxref\n ");
    accepts("\n%%EOF", "\r%%EOF", "\r\n%%EOF");
    refuses("\n%%EOF", " %%EOF", " \n%%EOF", "\n\n%%EOF", "\u0000\n%%EOF", "\n%EOF", "\n%%EOf");
  }

  /** O editor que acrescenta uma revisão nem sempre põe um fim de linha antes dela. */
  @Test
  void everyRevisionIsReadTheSameWay() throws IOException {
    HostilePdfs.Writer pdf = pdf().body().object(4, "(old)");
    int first = pdf.size();
    String old = new String(pdf.table(), StandardCharsets.ISO_8859_1);
    for (String[] change :
        new String[][] {{"%%EOF\n", "%%EOF"}, {"startxref\n", "startxref "}, {"0 5\n", "0  5\n"}}) {
      String kept = old.replace(change[0], change[1]);
      int four = kept.length();
      String body = kept + "4 0 obj\n(new)\nendobj\n";
      String table =
          "xref\n4 1\n%010d 00000 n \ntrailer\n<</Size 5/Root 1 0 R/Prev %d>>\nstartxref\n%d\n%%%%EOF"
              .formatted(four, first, body.length());
      assertThat(refusal(ascii(body + table), LIMITS))
          .as(change[1])
          .isEqualTo(change[1].equals("%%EOF") ? null : PdfRefusal.MALFORMED);
    }
  }

  /** O último {@code startxref} é o fim de uma seção lida, e não um escrito depois dela. */
  @Test
  void theLastStartxrefEndsASectionOfTheTable() throws IOException {
    String text = new String(HostilePdfs.clean(), StandardCharsets.ISO_8859_1);
    String end = text.substring(text.lastIndexOf("startxref"));
    assertThat(refusal(ascii(text + end), LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
    assertThat(refusal(ascii(text + "4 0 obj\n(a)\nendobj\n" + end), LIMITS))
        .isEqualTo(PdfRefusal.MALFORMED);
  }

  private static String inStream() {
    return new String(pdf().body().tableInStream(), StandardCharsets.ISO_8859_1);
  }

  private static void requireStream(PdfRefusal expected, String part, String... others)
      throws IOException {
    String text = inStream();
    int table = text.indexOf("4 0 obj");
    String tail = text.substring(table);
    assertThat(refusal(ascii(text), LIMITS)).isNull();
    assertThat(tail).contains(part);
    for (String other : others) {
      byte[] changed = ascii(text.substring(0, table) + tail.replace(part, other));
      assertThat(refusal(changed, LIMITS)).as(part + " -> " + other).isEqualTo(expected);
    }
  }

  @Test
  void aStreamTableIsAWellFormedObject() throws IOException {
    requireStream(null, "4 0 obj\n", "4 0 obj", "4\n0\nobj\r\n");
    requireStream(
        PdfRefusal.MALFORMED,
        "4 0 obj\n",
        "4 0 obj%c\n",
        "4%c\n0 obj\n",
        "4 0 obj\u0000",
        " 4 0 obj");
    requireStream(null, "\nstream\n", "stream\n", "\r\nstream\r\n");
    requireStream(
        PdfRefusal.MALFORMED,
        "\nstream\n",
        "\nstream\r",
        "\nstream \n",
        "\nstream",
        "%c\nstream\n");
    requireStream(null, "\nendstream\nendobj\n", "endstream endobj\n", "\r\nendstream\r\nendobj\n");
    requireStream(
        PdfRefusal.MALFORMED,
        "\nendstream\nendobj\n",
        "\n\nendstream\nendobj\n",
        " endstream\nendobj\n",
        "\nendstreamendobj\n",
        "\nendstream%c\nendobj\n",
        "\nendstream\n",
        "\nendstream\nendobj",
        "\nendstream\nendobj\n%c\n");
    requireStream(PdfRefusal.MALFORMED, "/Type/XRef", "", "/Type/ObjStm", "/Type null");
    requireStream(PdfRefusal.MALFORMED, "/Type/XRef", "/Type/XRef/Filter null");
    requireStream(PdfRefusal.MALFORMED, "/Root 1 0 R", "/Root 1 0 R%c\n", "/Root 1 0 R\u0000");
  }

  /** No arquivo híbrido, a tabela em fluxo não tem {@code startxref} próprio. */
  @Test
  void theStreamTableOfAHybridFileFollowsTheGrammarToo() throws IOException {
    for (String header : new String[] {"4 0 obj\n", "4 0 obj%c\n"}) {
      HostilePdfs.Writer pdf = pdf().body();
      int previous = pdf.size();
      pdf.table();
      int stream = pdf.size();
      pdf.raw(header + "<</Type/XRef/W[1 4 1]/Index[4 1]/Size 5/Length 6>>\nstream\n");
      pdf.raw("\u0001\u0000\u0000" + (char) (stream >>> 8) + (char) (stream & 255) + "\u0000");
      pdf.raw("\nendstream\nendobj\n");
      int start = pdf.size();
      pdf.raw("xref\n0 0\ntrailer\n<</Size 5/Root 1 0 R/Prev " + previous);
      pdf.raw("/XRefStm " + stream + ">>\nstartxref\n" + start + "\n%%EOF\n");
      assertThat(refusal(pdf.bytes(), LIMITS))
          .as(header)
          .isEqualTo(header.contains("%") ? PdfRefusal.MALFORMED : null);
    }
  }

  private static PdfRefusal ofObject(String value, boolean packed) throws IOException {
    HostilePdfs.Writer pdf =
        pdf()
            .object(1, "<</Type/Catalog/Pages 2 0 R/Extra 6 0 R>>")
            .object(2, "<</Type/Pages/Kids[3 0 R]/Count 1>>")
            .object(3, "<</Type/Page/Parent 2 0 R>>");
    if (!packed) {
      return refusal(pdf.object(6, value).table(), LIMITS);
    }
    pdf.stream(5, "/Type/ObjStm/N 1/First 4", ascii("6 0 " + value));
    byte[] rows = pdf.rows(9, Map.of(6, new int[] {5, 0}));
    return refusal(pdf.references(9, "/W[1 4 2]/Size 10", rows), LIMITS);
  }

  /** A isca e o que cada leitor mostra estão no {@code ReaderAgreementTest}. */
  @ParameterizedTest(name = "num fluxo de objetos: {0}")
  @ValueSource(booleans = {false, true})
  void everyObjectFollowsTheGrammar(boolean packed) throws IOException {
    for (String value :
        List.of(
            "<</A 1/B[1 2 0 R(a(b)\\))<0A f>]/C<</D/E/F true>>/G null/H false>>",
            "<</A -1.5/B +.5/C 4./D 12>>",
            "<</A\u00001%c >>\n/B(\r\n)>>",
            "<</A#20B 1/ 2>>",
            "<</A\u0080 1>>",
            "<</A\u00c3\u00a9 1/A\u00e9 2>>",
            "/A\u00ff",
            "[]",
            "(a\\(b)",
            "<>",
            "/Name",
            "-7")) {
      assertThat(ofObject(value, packed)).as(value).isNull();
    }
    for (String value :
        List.of(
            "<</A 1>",
            "<</A 1",
            "<</A>>",
            "<</A 1 2>>",
            "<<1/A>>",
            "<<(a) 1>>",
            "<</A 1]>>",
            "<</A[1>>",
            "<</A abc>>",
            "<</A truex>>",
            "<</A nul>>",
            "<</A 1e5>>",
            "<</A 1.2.3>>",
            "<</A ->>",
            "<</A .>>",
            "<</A 1-2>>",
            "<</A +1 0 R>>",
            "<</A 1 0 RR>>",
            "<</A R>>",
            "<</A{1}>>",
            "<</A(a>>",
            "<</A<0G>>>",
            "<</A<0A>>",
            "<</A#0G 1>>",
            "<</A#00 1>>",
            "<</A\u0001 1>>",
            "<</A\u001f 1>>",
            "<</A\u007f 1>>")) {
      assertThat(ofObject(value, packed)).as(value).isEqualTo(PdfRefusal.MALFORMED);
    }
  }

  /** No vetor, o que sobra da palavra valeria como outro valor. */
  @ParameterizedTest(name = "num fluxo de objetos: {0}")
  @ValueSource(booleans = {false, true})
  void aWordGluedToAnotherIsMalformedInAnArray(boolean packed) throws IOException {
    assertThat(ofObject("[true null 1 -2]", packed)).isNull();
    for (String value : List.of("[truenull]", "[nullnull]", "[true1]")) {
      assertThat(ofObject(value, packed)).as(value).isEqualTo(PdfRefusal.MALFORMED);
    }
  }

  /** No fluxo, cada leitor acha o objeto pela posição, e o que sobra depois dele não conta. */
  @Test
  void whatFollowsAnObjectMattersOnlyInTheBody() throws IOException {
    for (String value : List.of("<</A 1>>>", "[1]]", "(a) 5")) {
      assertThat(ofObject(value, false)).as(value).isEqualTo(PdfRefusal.MALFORMED);
      assertThat(ofObject(value, true)).as(value).isNull();
    }
  }

  @Test
  void theHeaderOfAnObjectIsReadAsWritten() throws IOException {
    String text = new String(HostilePdfs.clean(), StandardCharsets.ISO_8859_1);
    String page = "3 0 obj\n<<";
    assertThat(text).contains(page);
    for (String other : new String[] {"3 0\nobj <<", "3\n0 obj\n<<", "3\t0 obj\f<<"}) {
      assertThat(refusal(ascii(text.replace(page, other)), LIMITS)).as(other).isNull();
    }
    for (String other : new String[] {"3 00obj\n<<", "3 +0 obj<<", "+3 0 obj<<", "3 0 obj1<<"}) {
      assertThat(refusal(ascii(text.replace(page, other)), LIMITS))
          .as(other)
          .isEqualTo(PdfRefusal.MALFORMED);
      assertThat(other).hasSameSizeAs(page);
    }
  }

  @Test
  void theDepthIsLimitedInTheGrammarToo() throws IOException {
    int depth = LIMITS.depth();
    assertThat(ofObject("[".repeat(depth - 1) + "]".repeat(depth - 1), false)).isNull();
    assertThat(ofObject("[".repeat(depth + 1) + "]".repeat(depth + 1), false))
        .isEqualTo(PdfRefusal.LIMIT_EXCEEDED);
  }

  /** O dicionário do fim do arquivo passa por esta leitura antes de chegar ao PDFBox. */
  @Test
  void aTrailerNestedTooDeepIsRefusedBeforeTheStackEnds() throws IOException {
    int levels = 100_000;
    String deep = "/A" + "[".repeat(levels) + "]".repeat(levels) + "/Root 1 0 R";
    requireTail(PdfRefusal.LIMIT_EXCEEDED, "/Root 1 0 R", deep);
  }
}
