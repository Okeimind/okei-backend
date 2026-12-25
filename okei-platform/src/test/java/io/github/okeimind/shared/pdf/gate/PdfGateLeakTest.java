package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.pdf.BoundedPdf;
import io.github.okeimind.shared.pdf.HostilePdfs;
import io.github.okeimind.shared.pdf.PdfBusyException;
import io.github.okeimind.shared.pdf.PdfRefusedException;
import java.io.IOException;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Nada fica preso: nem a vaga, nem a contagem de documentos, nem o conteúdo. */
@Timeout(30)
class PdfGateLeakTest {

  private final PdfGate gate = TestPdfGate.gate(1);

  /** A vaga única só está livre se todo uso do teste a devolveu. */
  @AfterEach
  void everythingWasReleased() throws IOException {
    gate.enter().close();
    assertThat(BoundedPdf.nameMemory().openDocuments()).isZero();
  }

  @Test
  void closingTheUseClosesADocumentLeftOpen() throws IOException {
    PdfUse use = gate.enter();
    CheckedPdf forgotten = use.admit(TestPdfGate.inFile(HostilePdfs.clean()), TestPdfGate.CEILINGS);
    assertThat(BoundedPdf.nameMemory().openDocuments()).isEqualTo(1);

    use.close();

    assertThat(forgotten.isOpen()).isFalse();
    assertThatThrownBy(() -> forgotten.source().read(0, ByteBuffer.allocate(1)))
        .isInstanceOf(IOException.class);
  }

  /** Um uso esquecido aparece na contagem e na vaga que falta. */
  @Test
  void aUseThatIsNotClosedShows() throws IOException {
    PdfUse forgotten = gate.enter();
    forgotten.admit(TestPdfGate.inFile(HostilePdfs.clean()), TestPdfGate.CEILINGS);

    assertThat(BoundedPdf.nameMemory().openDocuments()).isEqualTo(1);
    assertThatThrownBy(gate::enter).isInstanceOf(PdfBusyException.class);
    forgotten.close();
  }

  @Test
  void aFailureOfTheCallerReleasesEverything() {
    assertThatThrownBy(
            () -> {
              try (PdfUse use = gate.enter();
                  CheckedPdf pdf =
                      use.admit(TestPdfGate.inFile(HostilePdfs.clean()), TestPdfGate.CEILINGS)) {
                throw new IllegalArgumentException("caller " + pdf.pages().size());
              }
            })
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aRefusedFileReleasesEverythingAndTheUseGoesOn() throws IOException {
    try (PdfUse use = gate.enter()) {
      for (byte[] content :
          new byte[][] {
            new byte[0], HostilePdfs.pageContentBomb(17 << 20), HostilePdfs.manyArrays(1_100_000)
          }) {
        assertThatThrownBy(() -> use.admit(TestPdfGate.inFile(content), TestPdfGate.CEILINGS))
            .isInstanceOf(PdfRefusedException.class);
        assertThat(BoundedPdf.nameMemory().openDocuments()).isZero();
      }
      use.admit(TestPdfGate.inFile(HostilePdfs.clean()), TestPdfGate.CEILINGS).close();
    }
  }

  /** Fechar duas vezes devolveria uma vaga a mais, e a memória reservada não bastaria. */
  @Test
  void closingTwiceReturnsThePermitOnce() throws IOException {
    PdfUse use = gate.enter();
    use.close();
    use.close();
    try (PdfUse again = gate.enter()) {
      assertThat(again).isNotNull();
      assertThatThrownBy(gate::enter).isInstanceOf(PdfBusyException.class);
    }
  }
}
