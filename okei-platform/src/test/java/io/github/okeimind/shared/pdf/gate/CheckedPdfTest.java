package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.pdf.BoundedPdf;
import io.github.okeimind.shared.pdf.HostilePdfs;
import io.github.okeimind.shared.pdf.PdfRefusal;
import io.github.okeimind.shared.pdf.PdfRefusedException;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** O documento conferido: o resumo, a conferência de entrada, a reabertura e as revisões. */
@Timeout(60)
class CheckedPdfTest {

  private final PdfGate gate = TestPdfGate.gate(1);

  private static String sha256(byte[] content) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
  }

  private static void assertRefused(PdfRefusal refusal, ThrowingOpen open) {
    assertThatThrownBy(open::run)
        .isInstanceOfSatisfying(
            PdfRefusedException.class, e -> assertThat(e.refusal()).isEqualTo(refusal));
  }

  private interface ThrowingOpen {
    void run() throws IOException;
  }

  @Test
  void theAdmittedPdfHasItsDocumentBytesAndDigest() throws Exception {
    byte[] content = HostilePdfs.clean();
    for (PdfIntake intake :
        new PdfIntake[] {TestPdfGate.inFile(content), TestPdfGate.inMemory(content)}) {
      try (PdfUse use = gate.enter();
          CheckedPdf pdf = use.admit(intake, TestPdfGate.CEILINGS)) {
        assertThat(pdf.sha256()).isEqualTo(sha256(content));
        assertThat(pdf.source().size()).isEqualTo(content.length);
        assertThat(pdf.pages()).hasSize(1);
        assertThat(pdf.document()).isSameAs(pdf.document());
      }
    }
  }

  @Test
  void onlyTheGateCreatesTheTypes() {
    for (Class<?> type :
        new Class<?>[] {PdfGate.class, PdfUse.class, CheckedPdf.class, PdfIntake.class}) {
      assertThat(type.getConstructors()).as(type.getSimpleName()).isEqualTo(new Constructor[0]);
    }
  }

  /** O conteúdo da página 2 só é lido por quem percorre o arquivo inteiro. */
  private static byte[] bombOnTheSecondPage() {
    return bombOnTheSecondPage(17);
  }

  private static byte[] bombOnTheSecondPage(int megabytes) {
    return new HostilePdfs.Writer()
            .object(1, "<</Type/Catalog/Pages 2 0 R>>")
            .object(2, "<</Type/Pages/Kids[3 0 R 4 0 R]/Count 2>>")
            .object(3, "<</Type/Page/Parent 2 0 R>>")
            .object(4, "<</Type/Page/Parent 2 0 R/Contents 5 0 R>>")
            .stream(
                5,
                "/Filter/FlateDecode",
                HostilePdfs.deflate(new byte[0], " ", (long) megabytes << 20))
            .table();
  }

  @Test
  void theEntryCheckReadsTheWholeFile() throws IOException {
    try (PdfUse use = gate.enter()) {
      assertRefused(
          PdfRefusal.LIMIT_EXCEEDED,
          () -> use.admit(TestPdfGate.inFile(bombOnTheSecondPage()), TestPdfGate.CEILINGS));
    }
  }

  /** Sem o percurso, a mesma bomba é recusada quando o conteúdo é lido. */
  @Test
  void aReopenedPdfSkipsTheWalkAndKeepsTheLimits() throws Exception {
    byte[] content = bombOnTheSecondPage();
    try (PdfUse use = gate.enter();
        CheckedPdf pdf =
            use.reopen(TestPdfGate.inFile(content), sha256(content), TestPdfGate.CEILINGS)) {
      PDDocument document = pdf.document();
      document.getPage(0).getContents().close();
      assertRefused(PdfRefusal.LIMIT_EXCEEDED, () -> document.getPage(1).getContents().close());
    }
  }

  @Test
  void otherContentThanTheRecordedIsNotReopened() throws Exception {
    byte[] content = HostilePdfs.clean();
    try (PdfUse use = gate.enter()) {
      for (String digest : new String[] {sha256(new byte[1]), "", sha256(content).substring(1)}) {
        assertThatThrownBy(
                () -> use.reopen(TestPdfGate.inFile(content), digest, TestPdfGate.CEILINGS))
            .isInstanceOf(PdfDigestMismatchException.class);
      }
      PdfIntake unrecorded = TestPdfGate.inFile(bombOnTheSecondPage(256));
      assertThatThrownBy(() -> use.reopen(unrecorded, null, TestPdfGate.CEILINGS))
          .isInstanceOf(PdfDigestMismatchException.class);
      assertThatThrownBy(unrecorded::finish).isInstanceOf(IllegalStateException.class);
      use.reopen(
              TestPdfGate.inFile(content),
              sha256(content).toUpperCase(Locale.ROOT),
              TestPdfGate.CEILINGS)
          .close();
    }
  }

  /** O PDF da plataforma parte de um documento que este uso já abriu, e é aberto do mesmo modo. */
  @Test
  void aProducedPdfNeedsAnOriginInTheSameUse() throws IOException {
    byte[] content = HostilePdfs.clean();
    try (PdfUse use = gate.enter()) {
      assertThatIllegalStateException()
          .isThrownBy(() -> use.openProduced(TestPdfGate.inMemory(content), TestPdfGate.CEILINGS));
      use.admit(TestPdfGate.inFile(content), TestPdfGate.CEILINGS).close();
      try (CheckedPdf produced =
          use.openProduced(TestPdfGate.inMemory(content), TestPdfGate.CEILINGS)) {
        assertThat(produced.pages()).hasSize(1);
      }
      assertRefused(
          PdfRefusal.MALFORMED,
          () ->
              use.openProduced(
                  TestPdfGate.inMemory(HostilePdfs.ascii("%PDF-1.7\n")), TestPdfGate.CEILINGS));
    }
  }

  // Revisões

  @Test
  void aRevisionIsThePrefixOfTheSameBytes() throws IOException {
    HostilePdfs.Writer pdf =
        new HostilePdfs.Writer().body().object(1, "<</Type/Catalog/Pages 2 0 R/Lang(old)>>");
    byte[] content = pdf.update(1, "<</Type/Catalog/Pages 2 0 R/Lang(new)>>");
    long first =
        new String(content, java.nio.charset.StandardCharsets.ISO_8859_1).indexOf("%%EOF") + 6;

    try (PdfUse use = gate.enter();
        CheckedPdf checked = use.admit(TestPdfGate.inFile(content), TestPdfGate.CEILINGS)) {
      assertThat(checked.document().getDocumentCatalog().getLanguage()).isEqualTo("new");
      try (BoundedPdf revision = checked.openRevision(first)) {
        assertThat(revision.document().getDocumentCatalog().getLanguage()).isEqualTo("old");
        assertThatIllegalStateException().isThrownBy(() -> checked.openRevision(first));
      }
      checked.openRevision(content.length).close();
      assertThatThrownBy(() -> checked.openRevision(content.length + 1L))
          .isInstanceOf(IndexOutOfBoundsException.class);
      assertRefused(PdfRefusal.MALFORMED, () -> checked.openRevision(first / 2));
    }
  }

  /** O objeto que só a revisão antiga referencia não aparece no documento final. */
  @Test
  void aBombOnlyInAnOldRevisionIsRefusedThere() throws IOException {
    byte[] bomb = HostilePdfs.deflate(new byte[0], " ", 17 << 20);
    HostilePdfs.Writer pdf =
        new HostilePdfs.Writer()
                .object(1, "<</Type/Catalog/Pages 2 0 R>>")
                .object(2, "<</Type/Pages/Kids[3 0 R]/Count 1>>")
                .object(3, "<</Type/Page/Parent 2 0 R/Contents 4 0 R>>")
                .stream(4, "/Filter/FlateDecode", bomb);
    byte[] content = pdf.update(4, "<</Length 0>>\nstream\n\nendstream");
    long first =
        new String(content, java.nio.charset.StandardCharsets.ISO_8859_1).indexOf("%%EOF") + 6;

    try (PdfUse use = gate.enter();
        CheckedPdf checked = use.admit(TestPdfGate.inFile(content), TestPdfGate.CEILINGS)) {
      assertRefused(PdfRefusal.LIMIT_EXCEEDED, () -> checked.openRevision(first));
      checked.openRevision(content.length).close();
    }
  }

  @Test
  void closingThePdfClosesTheOpenRevision() throws IOException {
    byte[] content = HostilePdfs.clean();
    BoundedPdf revision;
    try (PdfUse use = gate.enter();
        CheckedPdf checked = use.admit(TestPdfGate.inFile(content), TestPdfGate.CEILINGS)) {
      revision = checked.openRevision(content.length);
      assertThat(revision.document().getDocumentCatalog().getCOSObject().getCOSName(COSName.TYPE))
          .isEqualTo(COSName.CATALOG);
    }
    assertThat(revision.isOpen()).isFalse();
    assertThat(BoundedPdf.nameMemory().openDocuments()).isZero();
  }
}
