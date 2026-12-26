package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.shared.pdf.HostilePdfs;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A bomba num objeto que a tabela não lista: o modo tolerante a acha e esgota a memória. */
class OutOfTableObjectIT {

  @TempDir private Path directory;

  @Test
  void theHiddenBombExhaustsTheLenientModeAndIsRefusedByTheGate() throws Exception {
    byte[] bomb = HostilePdfs.deflate(new byte[0], " ", 512L << 20);
    Path file =
        Files.write(
            directory.resolve("hidden.pdf"),
            referringTo99()
                .raw("99 0 obj\n<</Filter/FlateDecode/Length " + bomb.length + ">>\nstream\n")
                .raw(new String(bomb, StandardCharsets.ISO_8859_1))
                .raw("\nendstream\nendobj\n")
                .table());

    assertThat(GateProcess.run(256, "lenient", file)).startsWith("OutOfMemoryError");
    assertThat(GateProcess.run(256, "admit", file)).startsWith("HIDDEN_OBJECT");
  }

  @Test
  void aReferenceToNothingIsNull() throws Exception {
    Path file = Files.write(directory.resolve("missing.pdf"), referringTo99().table());

    assertThat(GateProcess.run(256, "admit", file)).startsWith("opened 1");
  }

  private static HostilePdfs.Writer referringTo99() {
    return new HostilePdfs.Writer()
        .object(1, "<</Type/Catalog/Pages 2 0 R>>")
        .object(2, "<</Type/Pages/Kids[3 0 R]/Count 1>>")
        .object(3, "<</Type/Page/Parent 2 0 R/MediaBox[0 0 9 9]/Contents 99 0 R>>");
  }
}
