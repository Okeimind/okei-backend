package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.pdf.HostilePdfs;
import io.github.okeimind.shared.pdf.PdfRefusal;
import io.github.okeimind.shared.pdf.PdfRefusedException;
import java.io.IOException;
import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** A conferência de entrada percorre todo objeto, e não só as páginas. */
class AdmissionCheckIT {

  private static final byte[] BOMB = HostilePdfs.deflate(new byte[0], " ", 17 << 20);

  private static HostilePdfs.Writer twoPages(String catalog, String secondPage, String more) {
    return new HostilePdfs.Writer()
        .object(1, "<</Type/Catalog/Pages 2 0 R" + catalog + ">>")
        .object(2, "<</Type/Pages/Kids[3 0 R 4 0 R]/Count 2>>")
        .object(3, "<</Type/Page/Parent 2 0 R>>")
        .object(4, "<</Type/Page/Parent 2 0 R" + secondPage + ">>")
        .object(5, more);
  }

  static Stream<Named<byte[]>> bombs() {
    return Stream.of(
        Named.of(
            "contents of the second page",
            twoPages("", "/Contents 6 0 R", "null").stream(6, "/Filter/FlateDecode", BOMB).table()),
        Named.of(
            "image of the second page",
            twoPages("", "/Resources<</XObject<</I 6 0 R>>>>", "null").stream(
                    6, "/Subtype/Image/Filter/FlateDecode", BOMB)
                .table()),
        Named.of(
            "attachment",
            twoPages("/Names 5 0 R", "", "<</EmbeddedFiles<</Names[(a)<</EF<</F 6 0 R>>>>]>>>>")
                .stream(6, "/Filter/FlateDecode", BOMB)
                .table()),
        Named.of(
            "object nobody refers to",
            twoPages("", "", "null").stream(6, "/Filter/FlateDecode", BOMB).table()));
  }

  @ParameterizedTest
  @MethodSource("bombs")
  void aBombAnywhereInTheFileIsRefused(byte[] content) throws IOException {
    try (PdfUse use = TestPdfGate.gate(1).enter()) {
      assertThatThrownBy(() -> use.admit(TestPdfGate.inFile(content), TestPdfGate.CEILINGS))
          .isInstanceOfSatisfying(
              PdfRefusedException.class,
              e -> assertThat(e.refusal()).isEqualTo(PdfRefusal.LIMIT_EXCEEDED));
    }
  }

  @Test
  void theSameFileWithoutTheBombIsAdmitted() throws IOException {
    byte[] content =
        twoPages("", "/Contents 6 0 R", "null").stream(
                6, "/Filter/FlateDecode", HostilePdfs.deflate(new byte[0], " ", 1 << 20))
            .table();
    try (PdfUse use = TestPdfGate.gate(1).enter();
        CheckedPdf pdf = use.admit(TestPdfGate.inFile(content), TestPdfGate.CEILINGS)) {
      assertThat(pdf.pages()).hasSize(2);
    }
  }
}
