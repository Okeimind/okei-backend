package io.github.okeimind.shared.pdf;

import static io.github.okeimind.shared.pdf.TestPdfs.pdf;
import static io.github.okeimind.shared.pdf.TestPdfs.refusal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObjectKey;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Objeto que uma revisão marcou como livre e que outro ainda referencia. O PDFBox e outros leitores
 * mostram o objeto antigo; o formato manda ler nulo.
 */
@Timeout(60)
class FreedObjectTest {

  private static final PdfLimits LIMITS =
      new PdfLimits(3, 40, 2_000, 1 << 20, 20_000, 50_000, 4, 8);

  private static final String PAGE = "<</Type/Page/Parent 2 0 R/MediaBox[0 0 9 9]%s>>";
  private static final String LINK =
      "<</Type/Annot/Subtype/Link/Rect[0 0 1 1]/StructParent 0/A<</S/URI/URI(https://a.test)>>>>";
  private static final String FIELD = "<</FT/Tx/T(a)/Subtype/Widget/Rect[0 0 1 1]>>";

  /** Uma página e o objeto 4, com o que se acrescenta ao catálogo e à página. */
  private static HostilePdfs.Writer with(String catalog, String page, String freed) {
    return pdf()
        .body()
        .object(1, "<</Type/Catalog/Pages 2 0 R" + catalog + ">>")
        .object(3, PAGE.formatted(page))
        .object(4, freed);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "conteúdo||/Contents 4 0 R",
        "recursos||/Resources<</Font<</F 4 0 R>>>>",
        "anotação||/Annots[4 0 R]",
        "lista de anotações||/Annots 4 0 R",
        "aparência||/Annots[<</Subtype/Link/AP<</N 4 0 R>>>>]",
        "aparência de um campo||/Annots[<</Subtype/Widget/FT/Tx/AP<</N 4 0 R>>>>]",
        "ação da página||/AA<</O 4 0 R>>",
        "ação ao abrir|/OpenAction 4 0 R|",
        "ação do documento|/AA<</WC 4 0 R>>|",
        "JavaScript|/Names<</JavaScript<</Names[(a) 4 0 R]>>>>|",
        "destinos|/Dests 4 0 R|",
        "sumário|/Outlines<</First 4 0 R>>|",
        "ação de um item do sumário|/Outlines<</First<</A 4 0 R>>>>|",
        "destino de um item do sumário|/Outlines<</First<</Next<</Dest 4 0 R>>>>>>|",
        "estrutura fora de um item|/Outlines<</SE<</Obj 4 0 R>>>>|",
        "estrutura fora do sumário||/SE<</Obj 4 0 R>>",
        "outra entrada do catálogo|/Extra[4 0 R]|",
        "formulário|/AcroForm 4 0 R|",
        "marca de assinatura|/AcroForm<</SigFlags 4 0 R/Fields[]>>|",
        "recursos do formulário|/AcroForm<</DR 4 0 R/Fields[]>>|",
        "lista de campos|/AcroForm<</Fields 4 0 R>>|",
        "valor da assinatura|/AcroForm<</Fields[<</FT/Sig/V 4 0 R>>]>>|",
        "campo de cima||/Annots[<</Subtype/Widget/Parent 4 0 R>>]"
      })
  void whatIsShownRunOrSignedIsRefused(String name, String catalog, String page)
      throws IOException {
    HostilePdfs.Writer pdf =
        with(catalog == null ? "" : catalog, page == null ? "" : page, "<</Type/Annot>>");
    assertThat(refusal(pdf.freeing(4), LIMITS)).isEqualTo(PdfRefusal.HIDDEN_OBJECT);
  }

  /** A quantidade de assinaturas mudaria conforme o leitor. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "assinatura|[4 0 R]|<</FT/Sig/T(a)>>",
        "tipo herdado|[<</FT/Sig/Kids[4 0 R]>>]|<</T(a)>>",
        "tipo só no campo de cima|[4 0 R]|<</T(a)/Parent<</FT/Sig>>>>",
        "campo de assinatura abaixo|[4 0 R]|<</T(a)/Kids[<</FT/Sig>>]>>",
        "alcançado antes por um campo comum|[<</FT/Tx/Kids[<</Kids[4 0 R]>>]>><</FT/Sig/Kids[4 0 R]>>]|<</T(a)>>"
      })
  void aFreedSignatureFieldIsRefused(String name, String fields, String field) throws IOException {
    byte[] pdf = with("/AcroForm<</Fields" + fields + ">>", "", field).freeing(4);
    assertThat(refusal(pdf, LIMITS)).isEqualTo(PdfRefusal.HIDDEN_OBJECT);
  }

  /** O que um editor deixa ao apagar uma anotação, num arquivo marcado e num formulário. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "link apagado|/StructTreeRoot<</K<</S/Link/K[0<</Type/OBJR/Obj 4 0 R>>]>>>>||" + LINK,
        "link apagado, com sumário|/Outlines<</First<</Next<</SE<</K<</Obj 4 0 R>>>>>>>>>>||"
            + LINK,
        "campo comum|/AcroForm<</Fields[4 0 R]>>||" + FIELD,
        "parte de um campo comum|/AcroForm<</Fields[<</FT/Tx/Kids[4 0 R]>>]>>||" + FIELD,
        "opção de um grupo||/Annots[<</Subtype/Widget/Parent<</FT/Btn/Kids[4 0 R]>>>>]|" + FIELD
      })
  void whatAnEditorLeavesBehindIsReadAsNull(String name, String catalog, String page, String old)
      throws IOException {
    HostilePdfs.Writer pdf = with(catalog == null ? "" : catalog, page == null ? "" : page, old);
    try (BoundedPdf opened = TestPdfs.open(pdf.freeing(4), LIMITS)) {
      assertThat(valueOf4(opened)).as("before the check").isNull();
      opened.checkWholeFile();
      assertThat(opened.pages()).hasSize(1);
      assertThat(valueOf4(opened)).as("after the check").isNull();
      assertThat(opened.freedObjects())
          .singleElement()
          .isInstanceOfSatisfying(
              COSDictionary.class, before -> assertThat(before.containsKey(COSName.RECT)).isTrue());
    }
  }

  private static @Nullable COSBase valueOf4(BoundedPdf opened) {
    return opened.document().getDocument().getObjectFromPool(new COSObjectKey(4, 0)).getObject();
  }

  /** A ação do objeto antigo pode estar em outro que também foi liberado. */
  @Test
  void theOldContentIsFollowedToOtherFreedObjects() throws IOException {
    byte[] pdf =
        with("/StructTreeRoot<</K<</Obj 4 0 R>>>>", "", "<</Subtype/Link/A 5 0 R>>")
            .object(5, "<</S/JavaScript/JS(app.alert)>>")
            .freeing(4, 5);
    try (BoundedPdf opened = TestPdfs.open(pdf, LIMITS)) {
      opened.checkWholeFile();
      assertThat(opened.freedObjects())
          .anySatisfy(old -> assertThat(((COSDictionary) old).containsKey(COSName.JS)).isTrue());
    }
  }

  /** O campo comum apagado é aceito na lista do campo, e não onde a página o desenha. */
  @Test
  void aDeletedWidgetStillOnThePageIsRefused() throws IOException {
    byte[] pdf =
        with("/AcroForm<</Fields[<</FT/Tx/Kids[4 0 R]>>]>>", "/Annots[4 0 R]", FIELD).freeing(4);
    assertThat(refusal(pdf, LIMITS)).isEqualTo(PdfRefusal.HIDDEN_OBJECT);
  }

  /** O mesmo dicionário é formulário e recurso da página: o que se desenha manda. */
  @Test
  void theExceptionIsOfThePathAndNotOfTheObject() throws IOException {
    for (String entry : new String[] {"/AcroForm 5 0 R", "/Outlines<</First 5 0 R>>"}) {
      byte[] pdf =
          with(entry, "/Resources<</ColorSpace 5 0 R>>", LINK)
              .object(5, "<</Fields[/ICCBased 4 0 R]/SE[/ICCBased 4 0 R]>>")
              .freeing(4);
      assertThat(refusal(pdf, LIMITS)).as(entry).isEqualTo(PdfRefusal.HIDDEN_OBJECT);
    }
  }

  /** Cada lista sozinha: juntas no mesmo dicionário, a recusa de uma esconderia a outra. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "/AcroForm 5 0 R|<</Fields[/ICCBased 4 0 R]>>",
        "/Outlines<</First 5 0 R>>|<</SE[/ICCBased 4 0 R]>>"
      })
  void eachToleratedListIsRefusedWhereThePageUsesIt(String entry, String shared)
      throws IOException {
    byte[] tolerated = with(entry, "", LINK).object(5, shared).freeing(4);
    assertThat(refusal(tolerated, LIMITS)).isNull();
    byte[] drawn =
        with(entry, "/Resources<</ColorSpace<</C 5 0 R>>>>", LINK).object(5, shared).freeing(4);
    assertThat(refusal(drawn, LIMITS)).isEqualTo(PdfRefusal.HIDDEN_OBJECT);
  }

  @Test
  void aSignatureThatOnlyTheStructureReachesIsRefused() throws IOException {
    byte[] pdf = with("/StructTreeRoot<</K<</Obj 4 0 R>>>>", "", "<</FT/Sig>>").freeing(4);
    assertThat(refusal(pdf, LIMITS)).isEqualTo(PdfRefusal.HIDDEN_OBJECT);
  }

  @Test
  void beingAlsoInTheStructureDoesNotHelp() throws IOException {
    byte[] pdf = with("/StructTreeRoot<</K<</Obj 4 0 R>>>>", "/Annots[4 0 R]", LINK).freeing(4);
    assertThat(refusal(pdf, LIMITS)).isEqualTo(PdfRefusal.HIDDEN_OBJECT);
  }

  @Test
  void aFreedObjectThatNothingReferencesIsIgnored() throws IOException {
    try (BoundedPdf opened = TestPdfs.open(with("", "", LINK).freeing(4), LIMITS)) {
      opened.checkWholeFile();
      assertThat(opened.freedObjects()).isEmpty();
    }
  }

  @Test
  void aReferenceStreamFreesToo() throws IOException {
    byte[] shown = with("", "/Contents 4 0 R", "<<>>").freeingInStream(4);
    byte[] unused = with("", "", "<<>>").freeingInStream(4);

    assertThat(refusal(shown, LIMITS)).isEqualTo(PdfRefusal.HIDDEN_OBJECT);
    assertThat(refusal(unused, LIMITS)).isNull();
  }

  /** Liberado o fluxo de objetos, o que está dentro dele vale nulo para quem segue o formato. */
  @Test
  void freeingTheObjectStreamFreesWhatIsInside() throws IOException {
    HostilePdfs.Writer pdf = with("", "/Contents 5 0 R", "0");
    pdf.stream(6, "/Type/ObjStm/N 1/First 4", HostilePdfs.ascii("5 0 <<>>"));
    int previous = pdf.size();
    pdf.references(7, "/W[1 4 2]/Size 8", pdf.rows(7, Map.of(5, new int[] {6, 0})));
    assertThat(refusal(pdf.bytes(), LIMITS)).isNull();

    int start = pdf.size();
    pdf.raw("xref\n6 1\n0000000000 00001 f \ntrailer\n");
    pdf.raw("<</Size 8/Root 1 0 R/Prev " + previous + ">>\nstartxref\n" + start + "\n%%EOF\n");
    assertThat(refusal(pdf.bytes(), LIMITS)).isEqualTo(PdfRefusal.HIDDEN_OBJECT);
  }

  /** A tabela em fluxo do arquivo híbrido redefine o objeto que a tabela antiga lista. */
  @Test
  void aHybridFileRedefinesAnObjectInItsStream() throws IOException {
    HostilePdfs.Writer pdf = with("", "/Contents 4 0 R", "<<>>");
    int first = pdf.size();
    pdf.table();
    int object = pdf.size();
    pdf.raw("4 0 obj\n<</New true>>\nendobj\n");
    int stream = pdf.size();
    pdf.raw("5 0 obj\n<</Type/XRef/W[1 4 1]/Index[4 1]/Size 6/Length 6>>\nstream\n");
    pdf.raw("\u0001" + (char) (object >>> 24) + (char) (object >>> 16 & 255));
    pdf.raw("" + (char) (object >>> 8 & 255) + (char) (object & 255) + "\0");
    pdf.raw("\nendstream\nendobj\n");
    int start = pdf.size();
    pdf.raw("xref\n0 0\ntrailer\n<</Size 6/Root 1 0 R/Prev " + first);
    pdf.raw("/XRefStm " + stream + ">>\nstartxref\n" + start + "\n%%EOF\n");
    assertThat(refusal(pdf.bytes(), LIMITS)).isNull();

    byte[] wrapped = replaced(pdf, "/XRefStm " + stream, "/XRefStm " + (stream + (1L << 32)));
    assertThat(refusal(wrapped, LIMITS)).isEqualTo(PdfRefusal.MALFORMED);
  }

  /** O número que o híbrido libera na tabela em texto continua na tabela da revisão antiga. */
  @Test
  void whatAHybridFileFreesMayBeInTheOlderTable() throws IOException {
    HostilePdfs.Writer pdf = with("", "", "<<>>");
    int first = pdf.size();
    pdf.table();
    int stream = pdf.size();
    pdf.raw("5 0 obj\n<</Type/XRef/W[1 4 1]/Index[5 1]/Size 6/Length 6>>\nstream\n");
    pdf.raw("\u0001\0\0" + (char) (stream >>> 8) + (char) (stream & 255) + "\0");
    pdf.raw("\nendstream\nendobj\n");
    int start = pdf.size();
    pdf.raw("xref\n4 1\n0000000000 00001 f \ntrailer\n<</Size 6/Root 1 0 R/Prev " + first);
    pdf.raw("/XRefStm " + stream + ">>\nstartxref\n" + start + "\n%%EOF\n");
    assertThat(refusal(pdf.bytes(), LIMITS)).isNull();
  }

  private static byte[] replaced(HostilePdfs.Writer pdf, String text, String other) {
    return HostilePdfs.ascii(
        new String(pdf.bytes(), StandardCharsets.ISO_8859_1).replace(text, other));
  }

  /** Depois de uma faixa vazia, o PDFBox troca o número de cada entrada da tabela em fluxo. */
  @Test
  void anEmptyRangeInTheReferenceStreamIsRefused() throws IOException {
    for (String index : new String[] {"[0 5]", "[0 4 4 0 4 1]"}) {
      HostilePdfs.Writer pdf = pdf().body();
      byte[] file = pdf.references(4, "/W[1 4 2]/Size 5/Index" + index, pdf.rows(4, Map.of()));
      assertThat(refusal(file, LIMITS))
          .as(index)
          .isEqualTo(index.contains(" 0 ") ? PdfRefusal.MALFORMED : null);
    }
  }

  /** O número livre na revisão antiga e usado na nova não está livre. */
  @Test
  void aNumberTakenAgainIsNotFreed() throws IOException {
    byte[] pdf = with("", "/Contents 4 0 R", "<<>>").free(4).update(4, "<</New true>>");
    assertThat(refusal(pdf, LIMITS)).isNull();
  }

  @Test
  void theOldContentNeedsTheWholeCheck() throws IOException {
    try (BoundedPdf opened = TestPdfs.open(HostilePdfs.clean(), LIMITS)) {
      assertThatThrownBy(opened::freedObjects).isInstanceOf(IllegalStateException.class);
    }
  }
}
