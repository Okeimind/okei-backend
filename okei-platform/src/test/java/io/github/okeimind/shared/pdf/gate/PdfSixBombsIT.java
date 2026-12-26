package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.shared.pdf.HostilePdfs;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Cada bomba derruba o PDFBox puro com 256 MiB, o piso de cada uso, e é recusada pela porta. */
class PdfSixBombsIT {

  private static final long HALF_GIB = 512L << 20;

  @TempDir private Path directory;

  static Stream<Arguments> bombs() {
    return Stream.of(
        Arguments.of(
            "reference stream", HostilePdfs.referenceStreamBomb(HALF_GIB), "LIMIT_EXCEEDED"),
        Arguments.of("object stream", HostilePdfs.objectStreamBomb(HALF_GIB), "LIMIT_EXCEEDED"),
        Arguments.of("predictor row", HostilePdfs.predictorRow(200_000_000), "LIMIT_EXCEEDED"),
        Arguments.of(
            "zero width references", HostilePdfs.zeroWidthReferences(2_000_000_000), "MALFORMED"),
        Arguments.of("references", HostilePdfs.manyReferences(8 << 20), "LIMIT_EXCEEDED"),
        Arguments.of("page content", HostilePdfs.pageContentBomb(HALF_GIB), "LIMIT_EXCEEDED"),
        Arguments.of("arrays", HostilePdfs.manyArrays(12 << 20), "LIMIT_EXCEEDED"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("bombs")
  void theBombExhaustsPdfBoxAndIsRefusedByTheGate(String name, byte[] pdf, String refusal)
      throws Exception {
    Path file = Files.write(directory.resolve("bomb.pdf"), pdf);

    assertThat(GateProcess.run(256, "library", file)).startsWith("OutOfMemoryError");
    assertThat(GateProcess.run(256, "admit", file)).startsWith(refusal);
  }

  @Test
  void aCleanFileOpensInBoth() throws Exception {
    Path file = Files.write(directory.resolve("clean.pdf"), HostilePdfs.clean());

    assertThat(GateProcess.run(256, "library", file)).startsWith("opened 1");
    assertThat(GateProcess.run(256, "admit", file)).startsWith("opened 1");
  }
}
