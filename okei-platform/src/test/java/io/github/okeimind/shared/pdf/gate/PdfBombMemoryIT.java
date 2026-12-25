package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.shared.pdf.HostilePdfs;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** O arquivo pequeno que derruba quem o abre sem limite é recusado pela memória estimada. */
class PdfBombMemoryIT {

  /** Logo abaixo do teto de memória: dicionários de uma entrada, o tipo que mais ocupa a heap. */
  static byte[] worstAccepted() {
    return new HostilePdfs.Writer()
        .body()
        .object(4, "[" + "<</A 1>>".repeat(550_000) + "]")
        .table();
  }

  @TempDir private Path directory;

  /** São menos valores do que o teto de quantidade: quem segura é a memória. */
  @Test
  void emptyDictionariesAreRefusedByWhatTheyWouldOccupy() throws Exception {
    for (int count : new int[] {990_000, 3_000_000}) {
      Path file =
          Files.write(
              directory.resolve("bomb.pdf"),
              new HostilePdfs.Writer().body().object(4, "[" + "<<>>".repeat(count) + "]").table());

      assertThat(GateProcess.run(128, "library", file)).startsWith("OutOfMemoryError");
      assertThat(GateProcess.run(256, "admit", file)).startsWith("LIMIT_EXCEEDED");
    }
  }
}
