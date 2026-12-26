package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.internal.ratelimit.LocalBuckets;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * A memória do mapa de blocos cheio com o teto padrão, com a contagem de redes cheia, medida no
 * heap depois da coleta. São vinte mapas cheios de uma vez, para o resto da JVM pesar pouco na
 * média.
 */
class PrefixBucketMemoryTest {

  private static final int MAPS = 20;
  private static final long MIB = 1024 * 1024;

  private final TestLimiters limiters = new TestLimiters();

  @AfterEach
  void close() {
    limiters.close();
  }

  @Test
  void aFullMapOfAClassStaysNearTwoMegabytes() {
    int maxKeys = AddressRateLimitProperties.DEFAULT_PREFIX_BUCKET_MAX_KEYS;
    // A primeira medida carrega as classes e fica de fora.
    fill(1, maxKeys);
    long before = usedHeap();
    List<PrefixBuckets> full = fill(MAPS, maxKeys);
    long perMap = (usedHeap() - before) / MAPS;

    assertThat(full).allSatisfy(map -> assertThat(map.size()).isEqualTo(maxKeys));
    assertThat(perMap).as("bytes of a full map").isBetween(MIB, 4 * MIB);
  }

  private List<PrefixBuckets> fill(int maps, int maxKeys) {
    List<ClientAddress> addresses = new ArrayList<>(maxKeys);
    byte[] bytes = InetAddress.ofLiteral("2001:db8::1").getAddress();
    for (int i = 0; i < maxKeys + 100; i++) {
      bytes[4] = (byte) (i >> 8);
      bytes[5] = (byte) i;
      addresses.add(ClientAddress.of(address(bytes), 64));
    }
    List<PrefixBuckets> filled = new ArrayList<>();
    for (int i = 0; i < maps; i++) {
      PrefixBuckets buckets =
          limiters.limiters.prefixes(
              limiters.keys, BucketClass.PUBLIC_SIGN, new PerMinutePolicy(480), maxKeys);
      for (ClientAddress address : addresses) {
        byte[] network =
            limiters.keys.address(BucketClass.PUBLIC_SIGN, address, new PerMinutePolicy(30));
        if (buckets.reserve(address, network) instanceof LocalBuckets.Held held) {
          held.spend();
        }
      }
      filled.add(buckets);
    }
    return filled;
  }

  private static InetAddress address(byte[] bytes) {
    try {
      return InetAddress.getByAddress(bytes);
    } catch (UnknownHostException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  /** O menor uso visto depois de cada uma de algumas coletas. */
  private static long usedHeap() {
    long used = Long.MAX_VALUE;
    for (int i = 0; i < 5; i++) {
      System.gc();
      used = Math.min(used, ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
    }
    return used;
  }
}
