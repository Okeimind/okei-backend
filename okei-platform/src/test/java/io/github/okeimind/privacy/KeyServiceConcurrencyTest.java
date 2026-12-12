package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.shared.MutableClock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * {@link KeyService} com criação e leitura concorrentes, varredura e o relógio pulando o limite dos
 * 60 s, até um volume fixo de chaves criadas e de leituras. Depois da corrida, um serviço novo (sem
 * cache) abre cada chave criada, e cada subchave lida na corrida precisa ser a mesma que o serviço
 * novo deriva.
 */
class KeyServiceConcurrencyTest {

  /** Volume da corrida, perto do medido no gate; o teto de tempo só evita um teste sem fim. */
  private static final int TARGET_CREATED = 200_000;

  private static final long TARGET_READS = 1_000_000;
  private static final Duration LIMIT = Duration.ofSeconds(60);

  @Test
  void everyKeyReadIsTheRightOneAndEveryCreatedKeyStillOpens() throws Exception {
    MutableClock clock =
        new MutableClock(Instant.parse("2026-12-12T10:00:00.250Z"), ZoneOffset.UTC);
    InMemorySignerKeyRepository repository = new InMemorySignerKeyRepository();
    InMemoryKms kms = new InMemoryKms();
    KeyService keys = new KeyService(repository, kms, clock);
    List<UUID> created = new CopyOnWriteArrayList<>();
    Map<UUID, String> observed = new ConcurrentHashMap<>();
    AtomicLong reads = new AtomicLong();
    AtomicLong readFailures = new AtomicLong();
    AtomicLong createFailures = new AtomicLong();
    AtomicLong wrongSubkeys = new AtomicLong();
    AtomicBoolean running = new AtomicBoolean(true);
    CountDownLatch start = new CountDownLatch(1);
    List<Thread> threads = new ArrayList<>();
    created.add(keys.create(UUID.randomUUID(), KeyEnvironment.PRODUCTION));

    for (int c = 0; c < 6; c++) {
      threads.add(
          Thread.ofPlatform()
              .unstarted(() -> {
                await(start);
                while (running.get()) {
                  try {
                    created.add(keys.create(UUID.randomUUID(), KeyEnvironment.SANDBOX));
                  } catch (RuntimeException e) {
                    createFailures.incrementAndGet();
                  }
                }
              }));
    }
    for (int r = 0; r < 8; r++) {
      int seed = r;
      threads.add(
          Thread.ofPlatform()
              .unstarted(() -> {
                SplittableRandom random = new SplittableRandom(seed);
                await(start);
                while (running.get()) {
                  UUID keyRef = created.get(random.nextInt(created.size()));
                  try {
                    String hmac = HexFormat.of().formatHex(keys.subkeys(keyRef).trailHmac());
                    reads.incrementAndGet();
                    String first = observed.putIfAbsent(keyRef, hmac);
                    if (first != null && !first.equals(hmac)) {
                      wrongSubkeys.incrementAndGet();
                    }
                  } catch (RuntimeException e) {
                    readFailures.incrementAndGet();
                  }
                  if (random.nextInt(16) == 0) {
                    keys.evict(keyRef);
                  }
                }
              }));
    }
    threads.add(
        Thread.ofPlatform()
            .unstarted(() -> {
              await(start);
              while (running.get()) {
                keys.sweepCaches();
              }
            }));
    threads.add(
        Thread.ofPlatform()
            .unstarted(() -> {
              await(start);
              while (running.get()) {
                clock.advance(Duration.ofSeconds(61));
                sleep(1);
              }
            }));

    threads.forEach(Thread::start);
    long began = System.nanoTime();
    start.countDown();
    while ((created.size() < TARGET_CREATED || reads.get() < TARGET_READS)
        && System.nanoTime() - began < LIMIT.toNanos()) {
      Thread.sleep(50);
    }
    long seconds = Duration.ofNanos(System.nanoTime() - began).toSeconds();
    running.set(false);
    for (Thread thread : threads) {
      thread.join();
    }

    KeyService fresh = new KeyService(repository, kms, clock);
    long lost = 0;
    long differentFromTheRace = 0;
    for (UUID keyRef : created) {
      try {
        String hmac = HexFormat.of().formatHex(fresh.subkeys(keyRef).trailHmac());
        String seen = observed.get(keyRef);
        if (seen != null && !seen.equals(hmac)) {
          differentFromTheRace++;
        }
      } catch (RuntimeException e) {
        lost++;
      }
    }
    String report =
        ("KeyService: %d chaves criadas, %d leituras, %d leituras com falha, %d criações com falha,"
                + " %d subchaves diferentes entre leituras, %d diferentes do serviço novo,"
                + " %d chaves que não abrem mais, em %d s%n")
            .formatted(
                created.size(),
                reads.get(),
                readFailures.get(),
                createFailures.get(),
                wrongSubkeys.get(),
                differentFromTheRace,
                lost,
                seconds);
    Path out = Path.of("target", "key-service-concurrency.txt");
    Files.createDirectories(out.getParent());
    Files.writeString(out, report);
    assertThat(created.size()).as(report).isGreaterThanOrEqualTo(TARGET_CREATED);
    assertThat(reads.get()).as(report).isGreaterThanOrEqualTo(TARGET_READS);
    assertThat(lost).as(report).isZero();
    assertThat(differentFromTheRace).as(report).isZero();
    assertThat(wrongSubkeys.get()).as(report).isZero();
    assertThat(readFailures.get()).as(report).isZero();
    assertThat(createFailures.get()).as(report).isZero();
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
