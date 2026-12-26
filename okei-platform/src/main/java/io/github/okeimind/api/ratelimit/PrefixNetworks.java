package io.github.okeimind.api.ratelimit;

import io.github.bucket4j.TimeMeter;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntConsumer;

/**
 * Quantas redes diferentes cada bloco de 48 bits do IPv6 mostrou no minuto, para medir a cota do
 * bloco com tráfego real. Conta os níveis de {@link #LEVELS} que um bloco alcança, cada um uma vez
 * por minuto.
 *
 * <p>A conta é uma estimativa de memória fixa: cada bloco tem um mapa de {@value #BITS} bits, a
 * rede marca um deles, e o número de redes sai de quantos ficaram livres. O erro típico é de 5% em
 * 1.024 redes e de 8% em 2.048. A instância acompanha os primeiros {@value #MAX_BLOCKS} blocos do
 * minuto, e os outros ficam fora da conta. Só entram aqui pedaços do HMAC, e nunca o endereço.
 */
final class PrefixNetworks {

  /** Redes no minuto a partir das quais o bloco conta em cada nível. */
  static final int[] LEVELS = {1, 4, 16, 64, 256, 1_024, 2_048};

  /** Blocos acompanhados por minuto. */
  static final int MAX_BLOCKS = 1_000;

  private static final int BITS = 512;
  private static final long WINDOW_NANOS = Duration.ofMinutes(1).toNanos();

  private final TimeMeter clock;
  private final Map<Long, long[]> blocks = new HashMap<>();
  private long since;

  PrefixNetworks(TimeMeter clock) {
    this.clock = Objects.requireNonNull(clock, "clock");
    this.since = clock.currentTimeNanos();
  }

  /**
   * Conta uma requisição.
   *
   * @param block resumo do bloco
   * @param network resumo da rede
   * @param reached recebe cada nível que o bloco alcança agora
   */
  synchronized void seen(byte[] block, byte[] network, IntConsumer reached) {
    long now = clock.currentTimeNanos();
    if (now - since >= WINDOW_NANOS) {
      blocks.clear();
      since = now;
    }
    Long id = ByteBuffer.wrap(block).getLong();
    long[] bits = blocks.get(id);
    if (bits == null) {
      if (blocks.size() >= MAX_BLOCKS) {
        return;
      }
      bits = new long[BITS / Long.SIZE];
      blocks.put(id, bits);
    }
    int bit = Math.floorMod(ByteBuffer.wrap(network).getLong(), BITS);
    long mask = 1L << bit;
    if ((bits[bit / Long.SIZE] & mask) != 0) {
      return;
    }
    double before = estimate(bits);
    bits[bit / Long.SIZE] |= mask;
    double after = estimate(bits);
    for (int level : LEVELS) {
      if (before < level && level <= after) {
        reached.accept(level);
      }
    }
  }

  /** Redes que deixariam livres tantos bits quantos estão livres. */
  private static double estimate(long[] bits) {
    int free = BITS;
    for (long word : bits) {
      free -= Long.bitCount(word);
    }
    return free == 0 ? Double.POSITIVE_INFINITY : BITS * Math.log((double) BITS / free);
  }

  /** Blocos acompanhados agora. */
  synchronized int size() {
    return blocks.size();
  }

  @Override
  public String toString() {
    return "PrefixNetworks[redacted]";
  }
}
