package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.pdf.HostilePdfs;
import io.github.okeimind.shared.pdf.PdfRefusal;
import io.github.okeimind.shared.pdf.PdfRefusedException;
import java.io.IOException;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.junit.jupiter.api.Test;

/** O mesmo arquivo, aberto de novo por outro processo ou papel, pelo resumo da entrada. */
class ReopenSameHashIT {

  private static String admittedDigest(byte[] content) throws IOException {
    try (PdfUse use = TestPdfGate.gate(1).enter();
        CheckedPdf pdf = use.admit(TestPdfGate.inFile(content), TestPdfGate.CEILINGS)) {
      return pdf.sha256();
    }
  }

  @Test
  void theDigestOfTheAdmissionOpensTheSameContent() throws IOException {
    byte[] content = HostilePdfs.ownNames("reopen", 50);
    String digest = admittedDigest(content);
    try (PdfUse use = TestPdfGate.gate(1).enter();
        CheckedPdf pdf = use.reopen(TestPdfGate.inFile(content), digest, TestPdfGate.CEILINGS)) {
      assertThat(pdf.sha256()).isEqualTo(digest);
      assertThat(pdf.pages()).hasSize(1);
    }
  }

  @Test
  void anotherContentIsRefusedBeforeItIsParsed() throws IOException {
    String digest = admittedDigest(HostilePdfs.clean());
    try (PdfUse use = TestPdfGate.gate(1).enter()) {
      for (byte[] other :
          List.of(HostilePdfs.ownNames("other", 5), HostilePdfs.ascii("not a pdf"))) {
        assertThatThrownBy(
                () -> use.reopen(TestPdfGate.inFile(other), digest, TestPdfGate.CEILINGS))
            .isInstanceOf(PdfDigestMismatchException.class);
      }
    }
  }

  /** O resumo confere, e mesmo assim o arquivo não abre pelo modo tolerante. */
  @Test
  void theReopeningIsAsStrictAsTheAdmission() throws IOException {
    byte[] content = HostilePdfs.concat(HostilePdfs.ascii("%PDF-1.7\n%"), HostilePdfs.clean());
    Loader.loadPDF(content).close();
    String digest = Digests.sha256(TestPdfGate.inMemory(content).finish());
    try (PdfUse use = TestPdfGate.gate(1).enter()) {
      assertThatThrownBy(
              () -> use.reopen(TestPdfGate.inFile(content), digest, TestPdfGate.CEILINGS))
          .isInstanceOfSatisfying(
              PdfRefusedException.class,
              e -> assertThat(e.refusal()).isEqualTo(PdfRefusal.MALFORMED));
    }
  }
}
