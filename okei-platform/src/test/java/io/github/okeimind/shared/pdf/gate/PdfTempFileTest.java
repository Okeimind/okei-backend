package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.pdf.HostilePdfs;
import io.github.okeimind.shared.pdf.PdfRefusedException;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** O arquivo temporário: só do dono, e sem nome no disco enquanto está em uso. */
class PdfTempFileTest {

  @TempDir private Path parent;

  @Test
  void theFileAndItsDirectoryBelongOnlyToTheOwner() throws IOException {
    Path file = TempFilePdfSource.create(parent);

    assertThat(Files.getPosixFilePermissions(file))
        .isEqualTo(PosixFilePermissions.fromString("rw-------"));
    assertThat(file.getParent()).isNotEqualTo(parent);
    assertThat(Files.getPosixFilePermissions(file.getParent()))
        .isEqualTo(PosixFilePermissions.fromString("rwx------"));
    try (FileChannel channel = TempFilePdfSource.openAndUnlink(file)) {
      assertThat(channel.size()).isZero();
      assertThat(parent).isEmptyDirectory();
    }
  }

  @Test
  void nothingIsLeftOnDiskWhileInUseNorAfterwards() throws IOException {
    PdfGate gate = TestPdfGate.gate(1);
    PdfIntake intake = PdfIntake.toTempFile(10_000, parent);
    intake.output().write(HostilePdfs.clean());
    assertThat(parent).isEmptyDirectory();

    try (PdfUse use = gate.enter();
        CheckedPdf pdf = use.admit(intake, TestPdfGate.CEILINGS)) {
      assertThat(pdf.source()).isInstanceOf(TempFilePdfSource.class);
      assertThat(pdf.document().getNumberOfPages()).isEqualTo(1);
      assertThat(parent).isEmptyDirectory();
    }
  }

  /** O descritor aberto seguraria o espaço do arquivo já sem nome. */
  @Test
  void theContentIsReleasedWhenTheFileIsRefusedOrTheUseFails() throws IOException {
    PdfGate gate = TestPdfGate.gate(1);
    PdfIntake refused = PdfIntake.toTempFile(10_000, parent);
    refused.output().write(1);
    try (PdfUse use = gate.enter()) {
      assertThatThrownBy(() -> use.admit(refused, TestPdfGate.CEILINGS))
          .isInstanceOf(PdfRefusedException.class);
    }
    PdfSource[] source = new PdfSource[1];
    assertThatThrownBy(
            () -> {
              try (PdfUse use = gate.enter();
                  CheckedPdf pdf =
                      use.admit(TestPdfGate.inFile(HostilePdfs.clean()), TestPdfGate.CEILINGS)) {
                source[0] = pdf.source();
                throw new IllegalArgumentException("failure of the caller");
              }
            })
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> source[0].read(0, java.nio.ByteBuffer.allocate(1)))
        .isInstanceOf(java.nio.channels.ClosedChannelException.class);
  }
}
