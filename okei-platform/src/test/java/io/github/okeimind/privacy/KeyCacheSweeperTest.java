package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.privacy.internal.keys.KeyCacheSweeper;
import io.github.okeimind.shared.MutableClock;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A varredura agendada tira do cache a chave vencida sem ninguém pedir o mesmo {@code key_ref}, e o
 * fim da instância esvazia o cache. O relógio é simulado; só a espera pelo agendador usa tempo
 * real.
 */
class KeyCacheSweeperTest {

  @TempDir Path directory;

  @Test
  void scheduledSweepRemovesTheExpiredKeyWithoutAnyRead() throws Exception {
    MutableClock clock =
        new MutableClock(Instant.parse("2026-12-12T10:00:00.250Z"), ZoneOffset.UTC);
    KeyService keys =
        new KeyService(
            new InMemorySignerKeyRepository(), TestMasterKeys.write(directory).kms(), clock);
    UUID first = keys.create(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    UUID second = keys.create(UUID.randomUUID(), KeyEnvironment.SANDBOX);
    keys.subkeys(first);
    clock.advance(Duration.ofSeconds(30));
    keys.subkeys(second);
    KeyCacheSweeper sweeper = new KeyCacheSweeper(keys, Duration.ofMillis(10));
    sweeper.start();
    try {
      clock.advance(Duration.ofSeconds(30).minusMillis(1));
      waitForTheSweeper();
      assertThat(keys.cachedSignerKeys()).as("59,999 s").isEqualTo(2);

      clock.advance(Duration.ofMillis(1));
      assertThat(awaitCachedKeys(keys, 1)).as("60 s, varredura sem leitura").isEqualTo(1);
    } finally {
      sweeper.stop();
    }
    assertThat(keys.cachedSignerKeys()).as("fim da instância").isZero();
    assertThat(sweeper.isRunning()).isFalse();
  }

  private static void waitForTheSweeper() throws InterruptedException {
    Thread.sleep(100);
  }

  private static int awaitCachedKeys(KeyService keys, int expected) throws InterruptedException {
    for (int i = 0; i < 200 && keys.cachedSignerKeys() != expected; i++) {
      Thread.sleep(10);
    }
    return keys.cachedSignerKeys();
  }
}
