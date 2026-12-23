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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import org.junit.jupiter.api.Test;

/**
 * {@link KeyService} com criação e leitura concorrentes, varredura, {@code evict} durante leitura e
 * o relógio pulando o limite dos 60 s. O critério é de correção: nenhuma chave perdida, nenhuma
 * subchave diferente entre as leituras e um serviço novo sem cache, nenhuma subchave diferente da
 * verdadeira nas chaves quentes, nenhuma falha de leitura nem de criação.
 *
 * <p>O volume é condição de parada, não asserção. A corrida para quando cria {@link Volume#created}
 * chaves, faz {@link Volume#reads} leituras e atinge os mínimos de cobertura, que são contados e
 * não dependem da velocidade da máquina: saltos de relógio de 61 s, {@code evict} de uma chave
 * quente com uma leitura dela em andamento e leituras das chaves quentes. A subchave verdadeira de
 * cada chave quente é calculada antes da corrida, por um serviço sem concorrência.
 *
 * <p>Se os mínimos não chegam depois de {@value #COVERAGE_BUDGET} vezes o volume de leituras, o
 * teste falha por cobertura. O teto de tempo existe só contra travamento e é folgado para máquina
 * carregada. Com {@code -Dokei.keys.concurrency.volume=true}, a corrida para no volume antigo (200
 * mil chaves e 1 milhão de leituras), fora do {@code verify}.
 */
class KeyServiceConcurrencyTest {

  /** Volumes da corrida. */
  record Volume(int created, long reads) {}

  static final Volume DEFAULT_VOLUME = new Volume(10_000, 100_000);
  static final Volume HEAVY_VOLUME = new Volume(200_000, 1_000_000);
  static final String HEAVY_PROPERTY = "okei.keys.concurrency.volume";

  static final int HOT_KEYS = 8;
  static final long MIN_CLOCK_JUMPS = 200;
  static final long MIN_EVICTS_DURING_READ = 500;

  /**
   * Leituras quentes mínimas. Com a cópia do cache fora da trava da entrada, a leitura quente com
   * subchave errada apareceu perto de uma vez a cada 30 mil numa máquina carregada, e a taxa cai
   * quando a carga cai; com 1 milhão de leituras quentes, a média medida por execução foi de 31, e
   * a chance de uma execução passar verde fica abaixo de uma em um milhão.
   */
  static final long MIN_HOT_READS = 1_000_000;

  /** Leituras entre dois saltos de relógio: o número de saltos segue as leituras, não o tempo. */
  static final long READS_PER_JUMP = 200;

  /** Múltiplo do volume de leituras depois do qual a falta de cobertura reprova. */
  static final long COVERAGE_BUDGET = 50;

  /** Só contra travamento: a corrida padrão leva segundos numa máquina livre. */
  static final Duration HANG_CEILING = Duration.ofMinutes(10);

  private static final Duration JUMP = Duration.ofSeconds(61);

  @Test
  void everyKeyReadIsTheRightOneAndEveryCreatedKeyStillOpens() throws Exception {
    Volume volume = Boolean.getBoolean(HEAVY_PROPERTY) ? HEAVY_VOLUME : DEFAULT_VOLUME;
    MutableClock clock =
        new MutableClock(Instant.parse("2026-12-12T10:00:00.250Z"), ZoneOffset.UTC);
    InMemorySignerKeyRepository repository = new InMemorySignerKeyRepository();
    InMemoryKms kms = new InMemoryKms();

    // Chaves quentes e a subchave verdadeira de cada uma, de um serviço sem concorrência.
    KeyService reference = new KeyService(repository, kms, clock);
    UUID[] hot = new UUID[HOT_KEYS];
    Map<UUID, String> truth = new ConcurrentHashMap<>();
    for (int i = 0; i < HOT_KEYS; i++) {
      hot[i] = reference.create(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
      truth.put(hot[i], hex(reference.subkeys(hot[i]).trailHmac()));
    }
    reference.clearCaches();

    Race race = new Race(volume, clock, new KeyService(repository, kms, clock), hot, truth);
    Race.Ending ending = race.run();

    KeyService fresh = new KeyService(repository, kms, clock);
    long lost = 0;
    long differentFromTheRace = 0;
    long checked = 0;
    for (int i = 0; i < race.createdCount(); i++) {
      UUID keyRef = race.created(i);
      checked++;
      try {
        String hmac = hex(fresh.subkeys(keyRef).trailHmac());
        String seen = race.observed.get(keyRef);
        if (seen != null && !seen.equals(hmac)) {
          differentFromTheRace++;
        }
      } catch (RuntimeException e) {
        lost++;
      }
    }
    String report =
        ("KeyService (%s): %d chaves criadas, %d conferidas pelo serviço novo, %d leituras, %d"
                + " leituras de chave quente, %d saltos de relógio de 61 s, %d evict durante"
                + " leitura, %d leituras com falha, %d criações com falha, %d subchaves diferentes"
                + " entre leituras, %d diferentes do serviço novo, %d leituras de chave quente com"
                + " subchave diferente da verdadeira, %d chaves que não abrem mais, fim por %s em"
                + " %d ms%n")
            .formatted(
                volume == HEAVY_VOLUME ? "volume antigo" : "volume padrão",
                race.createdCount(),
                checked,
                race.reads.get(),
                race.hotReads.get(),
                race.clockJumps.get(),
                race.evictsDuringRead.get(),
                race.readFailures.get(),
                race.createFailures.get(),
                race.wrongSubkeys.get(),
                differentFromTheRace,
                race.wrongHotSubkeys.get(),
                lost,
                ending,
                race.elapsed.toMillis());
    Path out = Path.of("target", "key-service-concurrency.txt");
    Files.createDirectories(out.getParent());
    Files.writeString(out, report);

    assertThat(ending)
        .as("travamento: a corrida não terminou em %s; %s", HANG_CEILING, report)
        .isNotEqualTo(Race.Ending.HANG);
    assertThat(ending)
        .as("cobertura: mínimos não atingidos em %d vezes o volume; %s", COVERAGE_BUDGET, report)
        .isEqualTo(Race.Ending.DONE);
    assertThat(race.createdCount()).as(report).isEqualTo(volume.created());
    assertThat(checked).as(report).isEqualTo(volume.created());
    assertThat(lost).as(report).isZero();
    assertThat(differentFromTheRace).as(report).isZero();
    assertThat(race.wrongSubkeys.get()).as(report).isZero();
    assertThat(race.wrongHotSubkeys.get()).as(report).isZero();
    assertThat(race.readFailures.get()).as(report).isZero();
    assertThat(race.createFailures.get()).as(report).isZero();
  }

  /** A corrida: criadores, leitores, varredura, saltos de relógio e {@code evict} das quentes. */
  static final class Race {

    enum Ending {
      DONE,
      COVERAGE,
      HANG
    }

    final Map<UUID, String> observed = new ConcurrentHashMap<>();
    final AtomicLong reads = new AtomicLong();
    final AtomicLong hotReads = new AtomicLong();
    final AtomicLong readFailures = new AtomicLong();
    final AtomicLong createFailures = new AtomicLong();
    final AtomicLong wrongSubkeys = new AtomicLong();
    final AtomicLong wrongHotSubkeys = new AtomicLong();
    final AtomicLong clockJumps = new AtomicLong();
    final AtomicLong evictsDuringRead = new AtomicLong();
    Duration elapsed = Duration.ZERO;

    private final Volume volume;
    private final MutableClock clock;
    private final KeyService keys;
    private final UUID[] hot;
    private final Map<UUID, String> truth;
    private final AtomicReferenceArray<UUID> created;
    private final AtomicInteger reserved = new AtomicInteger();
    private final AtomicInteger published = new AtomicInteger();
    private final AtomicIntegerArray hotInFlight;
    private final AtomicBoolean running = new AtomicBoolean(true);

    Race(Volume volume, MutableClock clock, KeyService keys, UUID[] hot, Map<UUID, String> truth) {
      this.volume = volume;
      this.clock = clock;
      this.keys = keys;
      this.hot = hot.clone();
      this.truth = truth;
      this.created = new AtomicReferenceArray<>(volume.created());
      this.hotInFlight = new AtomicIntegerArray(hot.length);
    }

    int createdCount() {
      return Math.min(published.get(), volume.created());
    }

    UUID created(int index) {
      return created.get(index);
    }

    Ending run() throws InterruptedException {
      List<Thread> threads = new ArrayList<>();
      CountDownLatch start = new CountDownLatch(1);
      for (int c = 0; c < 4; c++) {
        threads.add(Thread.ofPlatform().unstarted(() -> create(start)));
      }
      for (int r = 0; r < 8; r++) {
        int seed = r;
        threads.add(Thread.ofPlatform().unstarted(() -> read(start, seed)));
      }
      threads.add(Thread.ofPlatform().unstarted(() -> loop(start, keys::sweepCaches)));
      threads.add(Thread.ofPlatform().unstarted(() -> jumpClock(start)));
      threads.add(Thread.ofPlatform().unstarted(() -> evictHotDuringRead(start)));
      threads.forEach(Thread::start);

      long began = System.nanoTime();
      start.countDown();
      Ending ending;
      while (true) {
        if (done()) {
          ending = Ending.DONE;
          break;
        }
        if (reads.get() >= volume.reads() * COVERAGE_BUDGET) {
          ending = Ending.COVERAGE;
          break;
        }
        if (System.nanoTime() - began >= HANG_CEILING.toNanos()) {
          ending = Ending.HANG;
          break;
        }
        Thread.sleep(5);
      }
      running.set(false);
      for (Thread thread : threads) {
        thread.join(Duration.ofMinutes(1));
      }
      elapsed = Duration.ofNanos(System.nanoTime() - began);
      return ending;
    }

    private boolean done() {
      return published.get() >= volume.created()
          && reads.get() >= volume.reads()
          && clockJumps.get() >= MIN_CLOCK_JUMPS
          && evictsDuringRead.get() >= MIN_EVICTS_DURING_READ
          && hotReads.get() >= MIN_HOT_READS;
    }

    private void create(CountDownLatch start) {
      await(start);
      while (running.get()) {
        int slot = reserved.getAndIncrement();
        if (slot >= volume.created()) {
          return;
        }
        try {
          created.set(slot, keys.create(UUID.randomUUID(), KeyEnvironment.SANDBOX));
        } catch (RuntimeException e) {
          createFailures.incrementAndGet();
        }
        published.incrementAndGet();
      }
    }

    /** Metade das leituras vai a uma chave quente; a outra metade, a uma chave criada. */
    private void read(CountDownLatch start, int seed) {
      SplittableRandom random = new SplittableRandom(seed);
      await(start);
      while (running.get()) {
        int bound = createdCount();
        if (random.nextBoolean() || bound == 0) {
          readHot(random.nextInt(hot.length));
          continue;
        }
        UUID keyRef = created.get(random.nextInt(bound));
        if (keyRef == null) {
          continue;
        }
        try {
          String hmac = hex(keys.subkeys(keyRef).trailHmac());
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
    }

    private void readHot(int index) {
      UUID keyRef = hot[index];
      hotInFlight.incrementAndGet(index);
      try {
        String hmac = hex(keys.subkeys(keyRef).trailHmac());
        reads.incrementAndGet();
        hotReads.incrementAndGet();
        if (!hmac.equals(truth.get(keyRef))) {
          wrongHotSubkeys.incrementAndGet();
        }
      } catch (RuntimeException e) {
        readFailures.incrementAndGet();
      } finally {
        hotInFlight.decrementAndGet(index);
      }
    }

    /** Pula 61 s a cada {@value #READS_PER_JUMP} leituras. */
    private void jumpClock(CountDownLatch start) {
      await(start);
      long next = READS_PER_JUMP;
      while (running.get()) {
        if (reads.get() < next) {
          Thread.onSpinWait();
          continue;
        }
        clock.advance(JUMP);
        clockJumps.incrementAndGet();
        next = reads.get() + READS_PER_JUMP;
      }
    }

    /** Tira do cache a chave quente que tem uma leitura em andamento. */
    private void evictHotDuringRead(CountDownLatch start) {
      await(start);
      int index = 0;
      while (running.get()) {
        index = (index + 1) % hot.length;
        if (hotInFlight.get(index) > 0) {
          keys.evict(hot[index]);
          evictsDuringRead.incrementAndGet();
        } else {
          Thread.onSpinWait();
        }
      }
    }

    private void loop(CountDownLatch start, Runnable action) {
      await(start);
      while (running.get()) {
        action.run();
      }
    }

    private static void await(CountDownLatch latch) {
      try {
        latch.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }
}
