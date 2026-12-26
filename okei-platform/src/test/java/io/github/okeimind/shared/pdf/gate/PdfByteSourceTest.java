package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIOException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.pdf.PdfRefusal;
import io.github.okeimind.shared.pdf.PdfRefusedException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;
import java.util.function.Function;
import java.util.stream.Stream;
import org.apache.pdfbox.io.RandomAccessRead;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** As duas fontes de bytes, com o mesmo contrato, e a leitura do PDFBox sobre elas. */
class PdfByteSourceTest {

  private static final byte[] CONTENT = new byte[200_000];

  static {
    new Random(7).nextBytes(CONTENT);
  }

  static Stream<Named<Function<byte[], PdfIntake>>> intakes() {
    return Stream.of(
        Named.of("file", TestPdfGate::inFile), Named.of("memory", TestPdfGate::inMemory));
  }

  private static byte[] read(PdfSource source, long position, int length) throws IOException {
    ByteBuffer target = ByteBuffer.allocate(length);
    source.read(position, target);
    assertThat(target.hasRemaining()).isFalse();
    return target.array();
  }

  @ParameterizedTest
  @MethodSource("intakes")
  void aPartIsReadAtTheStartInTheMiddleAndAtTheEnd(Function<byte[], PdfIntake> intake)
      throws IOException {
    try (OwnedPdfSource source = intake.apply(CONTENT).finish()) {
      assertThat(source.size()).isEqualTo(CONTENT.length);
      for (int[] part : new int[][] {{0, 10}, {65_530, 12}, {60_000, 140_000}, {199_990, 10}}) {
        assertThat(read(source, part[0], part[1]))
            .isEqualTo(Arrays.copyOfRange(CONTENT, part[0], part[0] + part[1]));
      }
      assertThat(read(source, CONTENT.length, 0)).isEmpty();
    }
  }

  @ParameterizedTest
  @MethodSource("intakes")
  void aPartOutsideTheContentIsRefused(Function<byte[], PdfIntake> intake) throws IOException {
    try (OwnedPdfSource source = intake.apply(CONTENT).finish()) {
      for (int[] part : new int[][] {{-1, 1}, {199_991, 10}, {200_001, 0}}) {
        ByteBuffer target = ByteBuffer.allocate(part[1]);
        assertThatThrownBy(() -> source.read(part[0], target))
            .isInstanceOf(IndexOutOfBoundsException.class);
        assertThat(target.position()).isZero();
      }
    }
  }

  @ParameterizedTest
  @MethodSource("intakes")
  void aClosedSourceIsNotRead(Function<byte[], PdfIntake> intake) throws IOException {
    OwnedPdfSource source = intake.apply(CONTENT).finish();
    source.close();
    assertThatIOException().isThrownBy(() -> read(source, 0, 1));
  }

  @ParameterizedTest
  @MethodSource("intakes")
  void theContentIsHandedOverOnceAndNothingIsWrittenAfterwards(Function<byte[], PdfIntake> factory)
      throws IOException {
    PdfIntake intake = factory.apply(CONTENT);
    try (OwnedPdfSource source = intake.finish()) {
      assertThatIllegalStateException().isThrownBy(() -> intake.output().write(1));
      assertThatIllegalStateException().isThrownBy(intake::finish);
      intake.close();
      assertThat(read(source, 0, 3)).isEqualTo(Arrays.copyOf(CONTENT, 3));
    }
    PdfIntake discarded = factory.apply(CONTENT);
    discarded.close();
    assertThatIllegalStateException().isThrownBy(discarded::finish);
  }

  @Test
  void theIntakeHoldsNoMoreThanItsMaximum() throws IOException {
    for (PdfIntake intake : new PdfIntake[] {PdfIntake.toTempFile(10), PdfIntake.inMemory(10)}) {
      try (intake) {
        intake.output().write(new byte[9]);
        intake.output().write(1);
        assertThatThrownBy(() -> intake.output().write(1))
            .isInstanceOfSatisfying(
                PdfRefusedException.class,
                e -> assertThat(e.refusal()).isEqualTo(PdfRefusal.LIMIT_EXCEEDED));
      }
    }
  }

  /** O leitor da biblioteca e o daqui, nas mesmas posições, sobre o começo do conteúdo. */
  @Test
  void theReaderGivesPdfBoxTheSameBytesAsItsOwn() throws IOException {
    int length = 150_000;
    Random random = new Random(11);
    try (OwnedPdfSource source = TestPdfGate.inFile(CONTENT).finish();
        RandomAccessRead ours = new SourceReader(source, length);
        RandomAccessRead reference = new RandomAccessReadBuffer(Arrays.copyOf(CONTENT, length))) {
      assertThat(ours.length()).isEqualTo(length);
      for (int i = 0; i < 5000; i++) {
        int position = i == 0 ? length : random.nextInt(length + 1);
        ours.seek(position);
        reference.seek(position);
        assertThat(ours.isEOF()).isEqualTo(reference.isEOF());
        assertThat(ours.read()).isEqualTo(reference.read());
        int count = Math.min(random.nextInt(40_000), (int) (length - ours.getPosition()));
        byte[] left = new byte[count];
        byte[] right = new byte[count];
        ours.readFully(left);
        reference.readFully(right);
        assertThat(left).isEqualTo(right);
        assertThat(ours.getPosition()).isEqualTo(reference.getPosition());
      }
      try (RandomAccessRead view = ours.createView(100, 50)) {
        assertThat(view.length()).isEqualTo(50);
        assertThat((byte) view.read()).isEqualTo(CONTENT[100]);
      }
    }
  }

  @Test
  void theReaderDoesNotGoBeyondItsPartNorTheSource() throws IOException {
    try (OwnedPdfSource source = TestPdfGate.inMemory(CONTENT).finish()) {
      assertThatThrownBy(() -> new SourceReader(source, CONTENT.length + 1L))
          .isInstanceOf(IndexOutOfBoundsException.class);
      SourceReader reader = new SourceReader(source, 5);
      reader.seek(5);
      assertThat(reader.read()).isEqualTo(-1);
      assertThat(reader.read(new byte[3], 0, 3)).isEqualTo(-1);
      reader.close();
      assertThatIOException().isThrownBy(reader::read);
      assertThat(read(source, 0, 1)).hasSize(1);
    }
  }
}
