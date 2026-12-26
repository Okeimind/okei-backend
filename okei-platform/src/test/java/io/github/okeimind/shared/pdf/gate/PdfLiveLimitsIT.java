package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.shared.pdf.HostilePdfs;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Os limites valem enquanto o documento estiver aberto, e não só na abertura. */
class PdfLiveLimitsIT {

  @TempDir private Path directory;

  @Test
  void aLateReadAboveTheCeilingIsRefusedWithoutExhaustingTheMemory() throws Exception {
    Path file = Files.write(directory.resolve("late.pdf"), HostilePdfs.pageContentBomb(512L << 20));

    assertThat(GateProcess.run(256, "reopen", file)).startsWith("open LIMIT_EXCEEDED");
  }

  /** O valor do objeto comum só é criado quando alguém o lê. */
  @Test
  void theCountOfValuesGoesOnAfterTheOpening() throws Exception {
    byte[] arrays =
        new HostilePdfs.Writer()
            .object(1, "<</Type/Catalog/Pages 2 0 R>>")
            .object(2, "<</Type/Pages/Kids[3 0 R]/Count 1>>")
            .object(3, "<</Type/Page/Parent 2 0 R/Contents 4 0 R>>")
            .object(4, "[" + "[]".repeat(10 << 20) + "]")
            .table();
    Path file = Files.write(directory.resolve("late.pdf"), arrays);

    assertThat(GateProcess.run(256, "library", file)).startsWith("OutOfMemoryError");
    assertThat(GateProcess.run(256, "reopen", file)).startsWith("open LIMIT_EXCEEDED");
  }
}
