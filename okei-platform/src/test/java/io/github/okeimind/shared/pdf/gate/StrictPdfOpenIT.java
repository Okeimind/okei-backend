package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.pdf.HostilePdfs;
import io.github.okeimind.shared.pdf.PdfRefusal;
import io.github.okeimind.shared.pdf.PdfRefusedException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** O que o {@code Loader} da biblioteca conserta e a porta recusa. */
class StrictPdfOpenIT {

  private static HostilePdfs.Writer page() {
    byte[] text = HostilePdfs.ascii("BT /F 12 Tf 50 700 Td (Visible text) Tj ET");
    return new HostilePdfs.Writer()
            .object(1, "<</Type/Catalog/Pages 2 0 R>>")
            .object(2, "<</Type/Pages/Kids[3 0 R]/Count 1>>")
            .object(
                3,
                "<</Type/Page/Parent 2 0 R/MediaBox[0 0 600 800]/Contents 4 0 R/Resources<</Font<</F"
                    + " <</Type/Font/Subtype/Type1/BaseFont/Helvetica>>>>>>>>")
            .stream(4, "", text);
  }

  private static byte[] change(String old, String replacement) {
    String pdf = new String(page().table(), StandardCharsets.ISO_8859_1);
    int at = pdf.lastIndexOf(old);
    assertThat(at).isPositive();
    return HostilePdfs.ascii(pdf.substring(0, at) + replacement + pdf.substring(at + old.length()));
  }

  static Stream<Arguments> repaired() {
    String pdf = new String(page().table(), StandardCharsets.ISO_8859_1);
    String start = pdf.substring(pdf.lastIndexOf("startxref") + 10, pdf.lastIndexOf("%%EOF") - 1);
    String second = "%010d".formatted(pdf.indexOf("2 0 obj"));
    return Stream.of(
        Arguments.of(
            "startxref",
            change("startxref\n" + start, "startxref\n" + (Integer.parseInt(start) - 9))),
        Arguments.of("offset of an object", change(second, "%010d".formatted(1))),
        Arguments.of("no table", change("xref\n0 5", "xxxx\n0 5")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("repaired")
  void whatTheLibraryRepairsIsRefused(String defect, byte[] content) throws IOException {
    try (PDDocument repaired = Loader.loadPDF(content)) {
      assertThat(new PDFTextStripper().getText(repaired)).contains("Visible text");
    }
    try (PdfUse use = TestPdfGate.gate(1).enter()) {
      assertThatThrownBy(() -> use.admit(TestPdfGate.inFile(content), TestPdfGate.CEILINGS))
          .isInstanceOfSatisfying(
              PdfRefusedException.class,
              e -> assertThat(e.refusal()).isEqualTo(PdfRefusal.MALFORMED));
    }
  }

  @Test
  void aWellFormedPdfOpensOnceAndTheSameDocumentIsRead() throws IOException {
    try (PdfUse use = TestPdfGate.gate(1).enter();
        CheckedPdf pdf = use.admit(TestPdfGate.inFile(page().table()), TestPdfGate.CEILINGS)) {
      assertThat(new PDFTextStripper().getText(pdf.document())).contains("Visible text");
    }
  }
}
