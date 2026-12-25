package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Random;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Busca de um segredo de 60 bytes em arquivos de WAL montados aqui, com o cabeçalho no começo de
 * cada página. O {@link KeystoreWalCycleIT} confere o mesmo num servidor de verdade.
 */
class WalPagesTest {

  private static final int SECRET = 60;
  private static final int FIRST_PAGE = WalPages.PAGE - WalPages.LONG_HEADER;
  private static final int OTHER_PAGE = WalPages.PAGE - WalPages.SHORT_HEADER;

  private final Random random = new Random(20261225);

  /** Quantos bytes do segredo ficam antes da divisa: de nenhum a todos. */
  static IntStream bytesBeforeTheBoundary() {
    return IntStream.rangeClosed(0, SECRET);
  }

  @ParameterizedTest
  @MethodSource("bytesBeforeTheBoundary")
  void secretCutByAPageHeaderIsFoundWhereTheContiguousSearchFails(int before) {
    byte[] secret = bytes(SECRET);
    byte[] records = bytes(FIRST_PAGE + 2 * OTHER_PAGE);
    System.arraycopy(secret, 0, records, FIRST_PAGE + OTHER_PAGE - before, SECRET);

    byte[] file = file(records, 0);

    boolean cut = before > 0 && before < SECRET;
    assertThat(KeystorePartitions.contains(file, secret)).isEqualTo(!cut);
    assertThat(WalPages.contains(file, secret)).isTrue();
  }

  @ParameterizedTest
  @MethodSource("bytesBeforeTheBoundary")
  void secretCutBetweenTwoFilesIsFoundInOneOfThem(int before) {
    byte[] secret = bytes(SECRET);
    byte[] first = bytes(FIRST_PAGE + OTHER_PAGE);
    byte[] second = bytes(FIRST_PAGE + OTHER_PAGE);
    System.arraycopy(secret, 0, first, first.length - before, before);
    System.arraycopy(secret, before, second, 0, SECRET - before);

    byte[] one = file(first, 0);
    byte[] two = file(second, one.length);

    boolean cut = before > 0 && before < SECRET;
    assertThat(KeystorePartitions.contains(one, secret) || KeystorePartitions.contains(two, secret))
        .isEqualTo(!cut);
    assertThat(WalPages.contains(one, secret) || WalPages.contains(two, secret)).isTrue();
  }

  /** Sobrou só uma metade, porque a outra já foi sobrescrita: ainda conta como achado. */
  @ParameterizedTest
  @ValueSource(ints = {0, SECRET / 2})
  void halfOfTheSecretCounts(int from) {
    byte[] secret = bytes(SECRET);
    byte[] records = bytes(FIRST_PAGE);
    System.arraycopy(secret, from, records, 500, SECRET / 2);

    assertThat(WalPages.contains(file(records, 0), secret)).isTrue();
  }

  @Test
  void anotherSecretAndAZeroedFileAreNotFound() {
    byte[] records = bytes(FIRST_PAGE + OTHER_PAGE);

    assertThat(WalPages.contains(file(records, 0), bytes(SECRET))).isFalse();
    assertThat(WalPages.contains(new byte[2 * WalPages.PAGE], bytes(SECRET))).isFalse();
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 31, WalPages.PAGE})
  void secretOfASizeThatBreaksTheSearchByHalvesIsRefused(int size) {
    assertThatThrownBy(() -> WalPages.contains(new byte[WalPages.PAGE], bytes(size)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"on", "pglz", "lz4", "zstd"})
  void compressedPagesAreRefused(String setting) {
    assertThatThrownBy(() -> WalPages.requireUncompressed(setting))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("wal_compression is " + setting);
  }

  @Test
  void serverWithoutCompressionIsAccepted() {
    assertThatCode(() -> WalPages.requireUncompressed("off")).doesNotThrowAnyException();
  }

  /** A posição sem os cabeçalhos é o índice do byte nos registros, em dois segmentos seguidos. */
  @Test
  void usablePositionIsTheIndexOfTheByteInTheRecords() {
    byte[] records = bytes((int) (2 * WalPages.USABLE_IN_SEGMENT));
    int inSegment = (int) WalPages.USABLE_IN_SEGMENT;
    byte[] one = file(Arrays.copyOfRange(records, 0, inSegment), 0);
    byte[] two = file(Arrays.copyOfRange(records, inSegment, 2 * inSegment), one.length);
    assertThat(one).hasSize(WalPages.SEGMENT);

    for (int page = 0; page < 2 * WalPages.SEGMENT / WalPages.PAGE; page++) {
      int header =
          page % (WalPages.SEGMENT / WalPages.PAGE) == 0
              ? WalPages.LONG_HEADER
              : WalPages.SHORT_HEADER;
      for (int inPage : new int[] {header, header + 1, 4000, WalPages.PAGE - 1}) {
        int lsn = page * WalPages.PAGE + inPage;
        byte stored = lsn < WalPages.SEGMENT ? one[lsn] : two[lsn - WalPages.SEGMENT];
        assertThat(records[(int) WalPages.usable(lsn)]).as("LSN %d", lsn).isEqualTo(stored);
      }
    }
  }

  @Test
  void boundariesAreTheNextOnesFromThePosition() {
    long segment = WalPages.USABLE_IN_SEGMENT;

    assertThat(WalPages.pageBoundaryFrom(0)).isEqualTo(FIRST_PAGE);
    assertThat(WalPages.pageBoundaryFrom(FIRST_PAGE)).isEqualTo(FIRST_PAGE);
    assertThat(WalPages.pageBoundaryFrom(FIRST_PAGE + 1)).isEqualTo(FIRST_PAGE + OTHER_PAGE);
    assertThat(WalPages.pageBoundaryFrom(3 * segment + 1)).isEqualTo(3 * segment + FIRST_PAGE);
    assertThat(WalPages.pageBoundaryFrom(segment - 1))
        .as("a divisa do segmento não é divisa de página")
        .isEqualTo(segment + FIRST_PAGE);
    assertThat(WalPages.segmentBoundaryFrom(1)).isEqualTo(segment);
    assertThat(WalPages.segmentBoundaryFrom(segment)).isEqualTo(segment);
    assertThat(WalPages.segmentBoundaryFrom(segment + 1)).isEqualTo(2 * segment);
  }

  // Apoio

  private byte[] bytes(int size) {
    byte[] bytes = new byte[size];
    random.nextBytes(bytes);
    return bytes;
  }

  /** Os registros em páginas com cabeçalho; o endereço é o da primeira página. */
  private static byte[] file(byte[] records, long address) {
    int pages = 1 + Math.ceilDiv(Math.max(0, records.length - FIRST_PAGE), OTHER_PAGE);
    ByteBuffer file = ByteBuffer.allocate(pages * WalPages.PAGE).order(ByteOrder.LITTLE_ENDIAN);
    int written = 0;
    for (int page = 0; page < pages; page++) {
      int start = page * WalPages.PAGE;
      int header = page == 0 ? WalPages.LONG_HEADER : WalPages.SHORT_HEADER;
      file.putShort(start, (short) 0xD118);
      file.putInt(start + 4, 1);
      file.putLong(start + 8, address + start);
      int size = Math.min(WalPages.PAGE - header, records.length - written);
      file.put(start + header, records, written, size);
      written += size;
    }
    return file.array();
  }
}
