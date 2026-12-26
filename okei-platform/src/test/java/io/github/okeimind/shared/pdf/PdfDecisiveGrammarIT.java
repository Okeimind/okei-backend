package io.github.okeimind.shared.pdf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.pdf.gate.CheckedPdf;
import io.github.okeimind.shared.pdf.gate.PdfGate;
import io.github.okeimind.shared.pdf.gate.PdfUse;
import io.github.okeimind.shared.pdf.gate.TestPdfGate;
import java.io.IOException;
import java.util.stream.Stream;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Os arquivos medidos em outros leitores, pela porta completa e com os limites de produção. A porta
 * é uma só, com uma vaga: a recusa que não a devolvesse pararia o arquivo seguinte.
 */
@Timeout(30)
class PdfDecisiveGrammarIT {

  private static final PdfGate GATE = TestPdfGate.gate(1);

  static Stream<ReaderAgreementTest.Case> files() {
    return ReaderAgreementTest.files();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("files")
  void theWholeGateShowsTheDeclaredPageOrRefuses(ReaderAgreementTest.Case one) throws IOException {
    String expected = one.reading().gate();
    try (PdfUse use = GATE.enter()) {
      if (expected == null) {
        assertThatThrownBy(() -> use.admit(TestPdfGate.inFile(one.file()), TestPdfGate.CEILINGS))
            .isInstanceOfSatisfying(
                PdfRefusedException.class,
                e -> assertThat(e.refusal()).isEqualTo(PdfRefusal.MALFORMED));
        return;
      }
      try (CheckedPdf pdf = use.admit(TestPdfGate.inFile(one.file()), TestPdfGate.CEILINGS)) {
        assertThat(new PDFTextStripper().getText(pdf.document())).contains("VALOR " + expected);
      }
    }
  }
}
