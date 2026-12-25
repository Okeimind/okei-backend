package io.github.okeimind.shared.pdf;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * As bombas de verdade, num processo filho com 256 MiB de heap, o piso reservado a cada validação.
 * Cada arquivo derruba o PDFBox puro e é recusado pela leitura limitada.
 */
class PdfMemoryTest {

  private static final long HALF_GIB = 512L << 20;

  @TempDir private Path directory;

  static Stream<Arguments> bombs() {
    return Stream.of(
        Arguments.of("reference stream", HostilePdfs.referenceStreamBomb(HALF_GIB)),
        Arguments.of("object stream", HostilePdfs.objectStreamBomb(HALF_GIB)),
        Arguments.of("predictor row", HostilePdfs.predictorRow(200_000_000)),
        Arguments.of("references", HostilePdfs.manyReferences(8 << 20)),
        Arguments.of("page content", HostilePdfs.pageContentBomb(HALF_GIB)),
        Arguments.of("arrays", HostilePdfs.manyArrays(12 << 20)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("bombs")
  void theBombExhaustsPdfBoxAndIsRefusedHere(String name, byte[] pdf) throws Exception {
    Path file = Files.write(directory.resolve("bomb.pdf"), pdf);

    assertThat(open("plain", file)).startsWith("OutOfMemoryError");
    assertThat(open("bounded", file)).startsWith("LIMIT_EXCEEDED");
  }

  @Test
  void zeroWidthReferencesExhaustPdfBoxAndAreRefusedHere() throws Exception {
    Path file =
        Files.write(directory.resolve("bomb.pdf"), HostilePdfs.zeroWidthReferences(2_000_000_000));

    assertThat(open("plain", file)).startsWith("OutOfMemoryError");
    assertThat(open("bounded", file)).startsWith("MALFORMED");
  }

  @Test
  void aCleanFileOpensInBoth() throws Exception {
    Path file = Files.write(directory.resolve("clean.pdf"), HostilePdfs.clean());

    assertThat(open("plain", file)).startsWith("opened 1");
    assertThat(open("bounded", file)).startsWith("opened 1");
  }

  private static String open(String mode, Path file) throws IOException, InterruptedException {
    Process process =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx256m",
                "-XX:+UseSerialGC",
                "-Dorg.apache.commons.logging.Log=org.apache.commons.logging.impl.NoOpLog",
                "-cp",
                System.getProperty("java.class.path"),
                OpenPdfMain.class.getName(),
                mode,
                file.toString())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start();
    try {
      assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("child process ended").isTrue();
      return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
    } finally {
      process.destroyForcibly();
    }
  }
}
