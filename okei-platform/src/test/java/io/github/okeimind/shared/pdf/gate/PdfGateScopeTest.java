package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.pdf.HostilePdfs;
import io.github.okeimind.shared.pdf.PdfBusyException;
import java.io.IOException;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** O que cabe num uso da porta: uma vaga do começo ao fim e um documento por vez. */
@Timeout(30)
class PdfGateScopeTest {

  private static void assertNoPermit(PdfGate gate) {
    long start = System.nanoTime();
    assertThatThrownBy(gate::enter)
        .isInstanceOfSatisfying(
            PdfBusyException.class,
            e -> assertThat(e.reason()).isEqualTo(PdfBusyException.Reason.PERMITS));
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
  }

  /** A vaga cobre o original, o produzido e as revisões, e não volta entre um e outro. */
  @Test
  void thePermitCoversTheWholeUse() throws IOException {
    PdfGate gate = TestPdfGate.gate(1);
    byte[] content = HostilePdfs.clean();
    try (PdfUse use = gate.enter()) {
      assertNoPermit(gate);
      try (CheckedPdf original = use.admit(TestPdfGate.inFile(content), TestPdfGate.CEILINGS)) {
        original.openRevision(content.length).close();
        assertNoPermit(gate);
      }
      assertNoPermit(gate);
      use.openProduced(TestPdfGate.inMemory(content), TestPdfGate.CEILINGS).close();
      assertNoPermit(gate);
    }
    gate.enter().close();
  }

  @Test
  void aSecondDocumentWaitsForTheFirstToClose() throws IOException {
    PdfGate gate = TestPdfGate.gate(1);
    byte[] content = HostilePdfs.clean();
    try (PdfUse use = gate.enter()) {
      CheckedPdf first = use.admit(TestPdfGate.inFile(content), TestPdfGate.CEILINGS);
      assertThatIllegalStateException()
          .isThrownBy(() -> use.admit(TestPdfGate.inFile(content), TestPdfGate.CEILINGS));
      assertThatIllegalStateException()
          .isThrownBy(() -> use.openProduced(TestPdfGate.inMemory(content), TestPdfGate.CEILINGS));
      assertThat(first.pages()).hasSize(1);
      first.close();
      use.admit(TestPdfGate.inFile(content), TestPdfGate.CEILINGS).close();
    }
  }

  @Test
  void aClosedUseOpensNothing() throws IOException {
    PdfUse use = TestPdfGate.gate(1).enter();
    use.close();
    assertThatIllegalStateException()
        .isThrownBy(() -> use.admit(TestPdfGate.inFile(HostilePdfs.clean()), TestPdfGate.CEILINGS));
  }
}
