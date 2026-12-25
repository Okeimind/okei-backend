package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.shared.pdf.HostilePdfs;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** O piso de cada uso comporta o maior arquivo que a porta aceita. */
class PdfBombMemoryIT {

  /** Logo abaixo do teto de valores: dicionários vazios, o valor que mais ocupa a heap. */
  static byte[] worstAccepted() {
    return new HostilePdfs.Writer().body().object(4, "[" + "<<>>".repeat(990_000) + "]").table();
  }

  @TempDir private Path directory;

  /** Com 192 MiB sobra, no piso, o volume de nomes que pode estar à espera da limpeza. */
  @Test
  void theWorstAcceptedFileLeavesRoomForTheNamesThatWaitForTheCleanup() throws Exception {
    Path file = Files.write(directory.resolve("worst.pdf"), worstAccepted());

    assertThat(GateProcess.run(192, "admit", file)).startsWith("opened 1");
  }

  /** O selo e a validação leem uma revisão com o documento aberto: a heap deles é maior. */
  @Test
  void theWorstAcceptedFileAndItsRevisionNeedTheLargerFloor() throws Exception {
    HostilePdfs.Writer pdf =
        new HostilePdfs.Writer().body().object(4, "[" + "<<>>".repeat(990_000) + "]");
    byte[] content = pdf.update(1, "<</Type/Catalog/Pages 2 0 R>>");
    long first = new String(content, StandardCharsets.ISO_8859_1).indexOf("%%EOF") + 6;
    Path file = Files.write(directory.resolve("signed.pdf"), content);

    assertThat(GateProcess.run(256, "revision", file, first)).startsWith("OutOfMemoryError");
    assertThat(GateProcess.run(384, "revision", file, first)).startsWith("opened 1 and opened 1");
  }

  /** O mesmo arquivo, com o dobro de valores, já não caberia: quem segura é o teto. */
  @Test
  void theCeilingOfValuesIsWhatHoldsTheMemory() throws Exception {
    Path file =
        Files.write(
            directory.resolve("over.pdf"),
            new HostilePdfs.Writer()
                .body()
                .object(4, "[" + "<<>>".repeat(3_000_000) + "]")
                .table());

    assertThat(GateProcess.run(256, "library", file)).startsWith("OutOfMemoryError");
    assertThat(GateProcess.run(256, "admit", file)).startsWith("LIMIT_EXCEEDED");
  }
}
