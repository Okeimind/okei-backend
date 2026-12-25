package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Dez chamadas ao mesmo tempo, com o maior arquivo aceito e 256 MiB por vaga. */
class PdfGatePermitsIT {

  @TempDir private Path directory;

  @Test
  void theHeapOfThePermitsHoldsAnyNumberOfCallers() throws Exception {
    Path file = Files.write(directory.resolve("worst.pdf"), PdfBombMemoryIT.worstAccepted());

    assertThat(GateProcess.run(512, "callers", 2, 10, file))
        .startsWith("all opened, some refused first");
  }

  /** Com uma vaga por chamada, a mesma heap não basta: quem segura é a vaga. */
  @Test
  void withoutThePermitsTheSameCallersExhaustTheHeap() throws Exception {
    Path file = Files.write(directory.resolve("worst.pdf"), PdfBombMemoryIT.worstAccepted());

    assertThat(GateProcess.run(512, "callers", 10, 10, file)).startsWith("OutOfMemoryError");
  }
}
