package io.github.okeimind.api.paging;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Ids fixos nas fronteiras de sinal: o primeiro e o nono byte abaixo e acima de {@code 0x80}. Neles
 * a comparação do {@link UUID} do Java, com sinal, dá outra ordem que a do PostgreSQL, que compara
 * os 16 bytes sem sinal.
 */
public final class SignedIds {

  private static final int[] EDGES = {0x00, 0x7f, 0x80, 0xff};

  /** Os 16 ids: cada combinação do primeiro e do nono byte entre as quatro fronteiras. */
  public static final List<UUID> ACROSS_THE_SIGN = build();

  private SignedIds() {}

  private static List<UUID> build() {
    List<UUID> ids = new ArrayList<>();
    for (int high : EDGES) {
      for (int low : EDGES) {
        byte[] bytes = new byte[16];
        for (int i = 0; i < 16; i++) {
          bytes[i] = (byte) (0x11 * (i % 15) + 1);
        }
        bytes[0] = (byte) high;
        bytes[8] = (byte) low;
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        ids.add(new UUID(buffer.getLong(), buffer.getLong()));
      }
    }
    return List.copyOf(ids);
  }
}
