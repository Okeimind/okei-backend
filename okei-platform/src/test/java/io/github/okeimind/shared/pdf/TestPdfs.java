package io.github.okeimind.shared.pdf;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.jspecify.annotations.Nullable;

/** Abertura com limites pequenos, para o arquivo logo acima e o logo abaixo de cada um. */
final class TestPdfs {

  static final int STREAM = 20_000;
  static final PdfLimits LIMITS = new PdfLimits(3, 20, 400, 1 << 20, STREAM, 50_000, 4, 8);

  /** Abre, lê tudo e conta as páginas. Devolve o motivo da recusa, ou nulo. */
  static @Nullable PdfRefusal refusal(byte[] pdf, PdfLimits limits) throws IOException {
    try (BoundedPdf opened = open(pdf, limits)) {
      opened.checkWholeFile();
      opened.pages();
      return null;
    } catch (PdfRefusedException e) {
      assertThat(e.getCause()).isNull();
      return e.refusal();
    }
  }

  static BoundedPdf open(byte[] pdf, PdfLimits limits) throws IOException {
    return BoundedPdf.open(
        new RandomAccessReadBuffer(pdf),
        limits,
        IOUtils.createMemoryOnlyStreamCache(),
        HostilePdfs.CLEANUP);
  }

  static HostilePdfs.Writer pdf() {
    return new HostilePdfs.Writer();
  }

  private TestPdfs() {}
}
