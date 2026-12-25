package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.privacy.KeystorePartitions.Search;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** O que a busca nos arquivos do keystore pode concluir, sem o servidor. */
class KeystorePartitionsTest {

  /** Só o arquivo que não existe conta como ausente; o que existe vazio é vazio. */
  @Test
  void onlyTheMissingFileIsAbsent() {
    assertThat(KeystorePartitions.content(KeystorePartitions.ABSENT, "")).isEmpty();
    assertThat(KeystorePartitions.content(0, "")).hasValue(new byte[0]);
    assertThat(KeystorePartitions.content(0, "AQID\nBAU=\n")).hasValue(new byte[] {1, 2, 3, 4, 5});
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 2, 127, 137})
  void readThatFailsIsNotAnAbsentFile(int exitCode) {
    assertThatThrownBy(() -> KeystorePartitions.content(exitCode, ""))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("exit " + exitCode);
  }

  /** O que pode estar comprimido nunca dá a busca como prova de ausência. */
  @ParameterizedTest
  @CsvSource({
    "true, true, FOUND",
    "true, false, FOUND",
    "false, false, NOT_FOUND",
    "false, true, INCONCLUSIVE"
  })
  void searchDoesNotProveTheAbsenceOfWhatMayBeCompressed(
      boolean found, boolean compressible, Search expected) {
    assertThat(Search.of(found, compressible)).isEqualTo(expected);
  }
}
