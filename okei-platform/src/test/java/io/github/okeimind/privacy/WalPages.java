package io.github.okeimind.privacy;

import java.util.Arrays;

/**
 * O formato das páginas do WAL do PostgreSQL, no que a busca de um segredo no {@code pg_wal}
 * precisa. Cada página de 8 KB começa com um cabeçalho, de 24 bytes, ou de 40 na primeira do
 * segmento, e o registro que não cabe numa página continua depois do cabeçalho da seguinte, que
 * pode estar noutro arquivo. A busca por bytes seguidos não acha o segredo que caiu na divisa.
 */
final class WalPages {

  static final int PAGE = 8192;
  static final int SEGMENT = 16 * 1024 * 1024;
  static final int SHORT_HEADER = 24;
  static final int LONG_HEADER = 40;

  /** Bytes de registro que cabem num segmento, sem os cabeçalhos. */
  static final long USABLE_IN_SEGMENT =
      (long) (SEGMENT / PAGE) * (PAGE - SHORT_HEADER) - (LONG_HEADER - SHORT_HEADER);

  /** Metade menor que isto apareceria por acaso num arquivo. */
  private static final int SMALLEST_HALF = 16;

  private WalPages() {}

  /**
   * Diz se o arquivo traz o segredo, ou uma das metades dele. O segredo é menor que uma página, e
   * por isso uma divisa o corta uma vez só: com qualquer corte, uma das metades fica inteira, num
   * dos lados. Isso vale na divisa entre páginas, na divisa entre arquivos e no segmento reciclado,
   * em que o nome do arquivo muda e as páginas não. Não vale com {@code wal_compression} ligado:
   * ver {@link #requireUncompressed}.
   */
  static boolean contains(byte[] file, byte[] secret) {
    int middle = secret.length / 2;
    if (middle < SMALLEST_HALF || secret.length > PAGE - LONG_HEADER) {
      throw new IllegalArgumentException("secret size does not allow the search by halves");
    }
    return KeystorePartitions.contains(file, Arrays.copyOfRange(secret, 0, middle))
        || KeystorePartitions.contains(file, Arrays.copyOfRange(secret, middle, secret.length));
  }

  /**
   * Recusa a busca num servidor que comprime a imagem de página: o segredo iria comprimido para o
   * WAL, e a busca diria que ele não está lá.
   */
  static void requireUncompressed(String walCompression) {
    if (!walCompression.equals("off")) {
      throw new IllegalStateException(
          "wal_compression is " + walCompression + ": the search cannot see compressed pages");
    }
  }

  /** Bytes de registro antes do LSN, sem os cabeçalhos. */
  static long usable(long lsn) {
    long inSegment = lsn % SEGMENT;
    long page = inSegment / PAGE;
    long inPage = inSegment % PAGE;
    long before = lsn / SEGMENT * USABLE_IN_SEGMENT;
    if (page == 0) {
      return before + Math.max(0, inPage - LONG_HEADER);
    }
    return before
        + (PAGE - LONG_HEADER)
        + (page - 1) * (PAGE - SHORT_HEADER)
        + Math.max(0, inPage - SHORT_HEADER);
  }

  /** A primeira divisa entre páginas do mesmo segmento, em bytes úteis, a partir da posição. */
  static long pageBoundaryFrom(long usable) {
    long segment = usable / USABLE_IN_SEGMENT * USABLE_IN_SEGMENT;
    long boundary = segment + PAGE - LONG_HEADER;
    while (boundary < usable) {
      boundary += PAGE - SHORT_HEADER;
    }
    return boundary % USABLE_IN_SEGMENT == 0 ? boundary + PAGE - LONG_HEADER : boundary;
  }

  /** A primeira divisa entre segmentos, em bytes úteis, a partir da posição. */
  static long segmentBoundaryFrom(long usable) {
    return Math.ceilDiv(usable, USABLE_IN_SEGMENT) * USABLE_IN_SEGMENT;
  }
}
