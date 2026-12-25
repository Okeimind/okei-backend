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

  /** A largura escrita na tabela é o tamanho de uma linha dela, reservada antes de ler. */
  @Test
  void theWidthOfAReferenceIsCheckedBeforeTheRowIsReserved() throws Exception {
    for (String widths :
        new String[] {
          "[1000000000 1 0]", "[2000000000 1 0]", "[1 2000000000 0]", "[1 1 2000000000]"
        }) {
      Path file =
          Files.write(
              directory.resolve("row.pdf"),
              new HostilePdfs.Writer()
                  .body()
                  .references(4, "/W" + widths + "/Size 5", new byte[35]));

      assertThat(GateProcess.run(256, "admit", file)).as(widths).startsWith("MALFORMED");
    }
  }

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
