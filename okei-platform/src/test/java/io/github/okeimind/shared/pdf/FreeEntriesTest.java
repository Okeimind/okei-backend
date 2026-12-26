package io.github.okeimind.shared.pdf;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

class FreeEntriesTest {

  private static FreeEntries entries() {
    return new FreeEntries(
        new ValueBudget(
            new PdfLimits(1, 10, 10, 1 << 20, 10, 10, 1, 1), (number, generation) -> true));
  }

  @Test
  void aNumberIsFreedOnlyByANewerSection() {
    FreeEntries free = entries();
    free.section(false);
    free.inTable(4);
    assertThat(free.freedLater(4)).as("same section").isFalse();
    free.section(false);
    assertThat(free.freedLater(4)).isTrue();
    assertThat(List.of(free.freedLater(3), free.freedLater(5))).containsOnly(false);
  }

  /** A tabela em fluxo é lida antes de se saber que ela começa uma seção. */
  @Test
  void aStreamBelongsToTheSectionItStarts() {
    FreeEntries free = entries();
    free.section(false);
    free.beforeStream();
    free.inStream(4);
    free.section(true);
    assertThat(free.freedLater(4)).as("its own section").isFalse();
    free.section(false);
    assertThat(free.freedLater(4)).isTrue();
  }

  /** No arquivo híbrido o fluxo é da seção em curso, e não da seguinte. */
  @Test
  void theStreamOfAHybridFileBelongsToTheCurrentSection() {
    FreeEntries free = entries();
    free.section(false);
    free.beforeStream();
    free.inStream(4);
    free.beforeStream();
    free.inStream(6);
    free.section(true);
    assertThat(List.of(free.freedLater(4), free.freedLater(6))).containsExactly(true, false);
  }

  /** Só a tabela em texto da mesma seção conta, e não a de outra seção híbrida. */
  @Test
  void theTextTableOfAHybridFileIsTheOneOfItsSection() {
    FreeEntries free = entries();
    free.section(false);
    free.inTable(4);
    free.inTable(9);
    assertThat(free.freedInText(4)).as("before the stream is known").isFalse();
    free.beforeHybridStream();
    assertThat(List.of(free.freedInText(4), free.freedInText(9))).containsOnly(true);
    assertThat(List.of(free.freedInText(3), free.freedInText(5))).containsOnly(false);

    free.section(false);
    free.inTable(6);
    free.beforeHybridStream();
    assertThat(List.of(free.freedInText(4), free.freedInText(6))).containsExactly(false, true);
  }

  /** Faixas que se tocam, se cruzam e se repetem dão o mesmo que o conjunto de números. */
  @Test
  void theRangesAgreeWithTheSetOfNumbers() {
    Random random = new Random(7);
    for (int round = 0; round < 200; round++) {
      FreeEntries free = entries();
      Set<Long> expected = new HashSet<>();
      for (int section = 0; section < 4; section++) {
        for (int range = 0; range < 4; range++) {
          long start = random.nextInt(40);
          for (long number = start; number < start + 1 + random.nextInt(8); number++) {
            free.inTable(number);
            expected.add(number);
          }
        }
        free.section(false);
      }
      for (long number = 0; number < 50; number++) {
        assertThat(free.freedLater(number)).isEqualTo(expected.contains(number));
      }
    }
  }
}
