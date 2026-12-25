package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.privacy.KeyRequest.LockTimeouts;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyRepository;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite;
import io.github.okeimind.privacy.internal.keys.SignerKeyRepository.StoredSignerKey;
import io.github.okeimind.shared.PoolTimeouts;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * O que a reescrita diária custa a quem usa as chaves, com a rodada real do job em curso. Os
 * pedidos chegam em ritmo fixo ({@code okei.keystore.load.rate} por segundo), espalhados pelas
 * partições, a dois pools iguais ao do {@code ks_app}: um com os prazos do papel e outro sem {@code
 * lock_timeout} e com {@code statement_timeout} de 30 s, que espera a trava. O ritmo não baixa
 * quando o banco demora, para a fila do pool entrar na conta. Em paralelo, chaves são destruídas,
 * num pool próprio como o de outro processo, e a conferência das lápides lê páginas inteiras. A
 * falha de trava sai contada por partição, contra os pedidos feitos a ela.
 *
 * <p>O volume é o de {@code okei.keystore.load.rows}. O resultado vai para {@code
 * target/keystore-lock-timeout.txt}, e os tempos são registro. O teste só exige que a rodada
 * termine, que nenhuma falha seja de outro tipo e que as leituras em massa cheguem ao fim.
 */
@Testcontainers
class KeystoreLockTimeoutMeasureIT {

  private static final Path REPORT = Path.of("target", "keystore-lock-timeout.txt");
  private static final int POOL_SIZE = 4;

  /** Por partição: as chaves que as leituras repetem e as que são destruídas, uma vez cada. */
  private static final int READ_KEYS = 200;

  private static final int DOOMED_KEYS = 600;

  /** Servidor com {@code fsync}, como o do keystore; o padrão do Testcontainers o desliga. */
  @Container
  private static final PostgreSQLContainer KEYSTORE =
      KeystorePostgres.newContainer().withCommand("postgres");

  private final List<String> report = new ArrayList<>();
  private final List<List<UUID>> keys = new ArrayList<>();
  private final List<Queue<UUID>> doomed = new ArrayList<>();
  private final Queue<Throwable> unexpected = new ConcurrentLinkedQueue<>();

  @Test
  void measuresWhatTheRewriteCostsToTheReadsAndWritesOfKeys() throws Exception {
    long rows = KeystoreLoad.rows();
    int rate = Integer.getInteger("okei.keystore.load.rate", 50);
    KeystorePostgres keystore = KeystorePostgres.migrate(KEYSTORE);
    KeystoreLoad.fill(keystore, rows);
    KeystoreLoad.fillTombstones(keystore, rows);
    for (List<UUID> sample : KeystoreLoad.sample(keystore, READ_KEYS + DOOMED_KEYS)) {
      keys.add(sample.subList(0, READ_KEYS));
      doomed.add(new ConcurrentLinkedQueue<>(sample.subList(READ_KEYS, sample.size())));
    }
    line(
        "%d chaves, %d lápides, %d pedidos por segundo, pool de %d; carga da máquina %.1f",
        rows, rows, rate, POOL_SIZE, load());

    try (HikariDataSource failsFast = pool(keystore, "");
        HikariDataSource waits = pool(keystore, "-c lock_timeout=0 -c statement_timeout=30s");
        HikariDataSource destroys = pool(keystore, "");
        HikariDataSource bulk = pool(keystore, "");
        HikariDataSource maintainer = pool(keystore, "ks_maintainer", "")) {
      AtomicBoolean running = new AtomicBoolean(true);
      Collection<KeyRequest> fast = new ConcurrentLinkedQueue<>();
      Collection<KeyRequest> slow = new ConcurrentLinkedQueue<>();
      Collection<KeyRequest> writes = new ConcurrentLinkedQueue<>();
      Collection<KeyRequest> destructions = new ConcurrentLinkedQueue<>();
      Collection<KeyRequest> pages = new ConcurrentLinkedQueue<>();
      try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
        executor.submit(() -> arrivals(executor, running, rate, () -> read(failsFast, fast)));
        executor.submit(() -> arrivals(executor, running, rate, () -> read(waits, slow)));
        executor.submit(() ->
            arrivals(executor, running, Math.max(1, rate / 10), () -> write(failsFast, writes)));
        executor.submit(() ->
            arrivals(
                executor, running, Math.max(1, rate / 2), () -> destroy(destroys, destructions)));
        executor.submit(() -> expected(() -> bulkReads(bulk, running, pages)));
        TimeUnit.SECONDS.sleep(3);
        fast.clear();
        slow.clear();
        writes.clear();
        destructions.clear();

        long started = System.nanoTime();
        KeystoreRewrite.Round round;
        try {
          round =
              new KeystoreRewrite(
                      maintainer,
                      Clock.systemUTC(),
                      new SimpleMeterRegistry(),
                      KeystoreRewrite.DEFAULT_LOCK_TIMEOUT)
                  .rewriteNow();
        } finally {
          running.set(false);
        }
        double seconds = (System.nanoTime() - started) / 1e9;

        line(
            "rodada da reescrita com o ciclo de WAL: %.1f s; %d de 16 partições; carga %.1f",
            seconds, round.rewritten().size(), load());
        assertThat(round.rewritten()).isNotEmpty();
      }
      describe("leituras com os prazos do papel", fast);
      describe("leituras que esperam a trava", slow);
      describe("chaves novas com os prazos do papel", writes);
      describe("destruições com os prazos do papel", destructions);
      describe("páginas de 10.000 chaves presentes, com repetição", pages);
      assertThat(unexpected).isEmpty();
      for (Collection<KeyRequest> requests : List.of(fast, writes, destructions)) {
        assertThat(requests)
            .isNotEmpty()
            .extracting(KeyRequest::failure)
            .isSubsetOf(null, KeyRequest.LOCK_TIMEOUT, "sem conexão");
      }
      assertThat(pages).isNotEmpty().allSatisfy(page -> assertThat(page.failure()).isNull());
    } finally {
      Files.createDirectories(REPORT.getParent());
      Files.writeString(REPORT, String.join("\n", report) + "\n");
    }
  }

  private void arrivals(
      ExecutorService executor, AtomicBoolean running, int rate, Runnable request) {
    long interval = TimeUnit.SECONDS.toNanos(1) / rate;
    long next = System.nanoTime();
    while (running.get()) {
      executor.submit(() -> expected(request));
      next += interval;
      LockSupport.parkNanos(next - System.nanoTime());
    }
  }

  /** Guarda o erro que não é falha do banco: na tarefa do executor, ele sumiria. */
  private void expected(Runnable request) {
    try {
      request.run();
    } catch (RuntimeException | AssertionError e) {
      unexpected.add(e);
    }
  }

  private void read(HikariDataSource pool, Collection<KeyRequest> requests) {
    int partition = ThreadLocalRandom.current().nextInt(KeyRequest.PARTITIONS);
    List<UUID> candidates = keys.get(partition);
    UUID key = candidates.get(ThreadLocalRandom.current().nextInt(candidates.size()));
    timed(partition, requests, () -> new JdbcSignerKeyRepository(pool).signerKey(key));
  }

  private static void write(HikariDataSource pool, Collection<KeyRequest> requests) {
    StoredSignerKey key =
        new StoredSignerKey(
            UUID.randomUUID(), UUID.randomUUID(), KeyEnvironment.PRODUCTION, new byte[60], 1);
    timed(
        -1, requests, () -> new JdbcSignerKeyRepository(pool).insertSignerKey(key, Instant.now()));
  }

  private void destroy(HikariDataSource pool, Collection<KeyRequest> requests) {
    int partition = ThreadLocalRandom.current().nextInt(KeyRequest.PARTITIONS);
    UUID key = doomed.get(partition).poll();
    if (key == null) {
      throw new IllegalStateException("no key left to destroy in the partition");
    }
    Tombstone tombstone = new Tombstone(key, Instant.now(), DestructionReason.values()[0]);
    timed(
        partition,
        requests,
        () -> assertThat(new JdbcSignerKeyRepository(pool).destroy(tombstone, () -> {})).isTrue());
  }

  private void bulkReads(
      HikariDataSource pool, AtomicBoolean running, Collection<KeyRequest> requests) {
    List<UUID> page = new ArrayList<>();
    keys.forEach(page::addAll);
    while (page.size() < 10_000) {
      page.add(UUID.randomUUID());
    }
    while (running.get()) {
      timed(-1, requests, () -> new JdbcSignerKeyRepository(pool).presentKeys(page));
    }
  }

  private static void timed(int partition, Collection<KeyRequest> requests, Runnable call) {
    long arrived = System.nanoTime();
    String failure = null;
    try {
      call.run();
    } catch (KeystoreAccessException e) {
      String state = e.sqlState();
      failure = state.equals(KeystoreAccessException.UNKNOWN) ? "sem conexão" : state;
    }
    requests.add(new KeyRequest(partition, arrived, System.nanoTime() - arrived, failure));
  }

  private void describe(String title, Collection<KeyRequest> requests) {
    List<KeyRequest> failed = requests.stream().filter(r -> r.failure() != null).toList();
    List<Long> nanos = requests.stream().map(KeyRequest::nanos).sorted().toList();
    line(
        "%s: %d pedidos, %d falhas (%.2f%%), p50 %.1f ms, p99 %.1f ms, máximo %.0f ms",
        title,
        requests.size(),
        failed.size(),
        100.0 * failed.size() / Math.max(1, requests.size()),
        at(nanos, 0.5),
        at(nanos, 0.99),
        at(nanos, 1.0));
    failed.stream()
        .map(KeyRequest::failure)
        .distinct()
        .sorted()
        .forEach(state ->
            line(
                "  %s: %d", state, failed.stream().filter(r -> state.equals(r.failure())).count()));
    for (LockTimeouts timeouts : KeyRequest.lockTimeouts(requests)) {
      line(
          "  partição %02d: %d de %d pedidos com 55P03 (%.1f%%), em %.1f s",
          timeouts.partition(),
          timeouts.failures(),
          timeouts.requests(),
          timeouts.percent(),
          timeouts.seconds());
    }
  }

  private static double at(List<Long> sorted, double quantile) {
    return sorted.isEmpty()
        ? 0
        : sorted.get((int) Math.min(sorted.size() - 1, sorted.size() * quantile)) / 1e6;
  }

  private static HikariDataSource pool(KeystorePostgres keystore, String options) throws Exception {
    return pool(keystore, "ks_app", options);
  }

  private static HikariDataSource pool(KeystorePostgres keystore, String role, String options)
      throws Exception {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(keystore.jdbcUrl());
    config.setUsername(role);
    config.setPassword(keystore.passwordOf(role));
    config.setMaximumPoolSize(POOL_SIZE);
    config.setConnectionTimeout(2_000);
    config.addDataSourceProperty("options", options);
    // O cliente não corta nada aqui: o que a medição conta é o prazo do servidor.
    new PoolTimeouts(Duration.ofSeconds(2), Duration.ofSeconds(60), Duration.ofSeconds(3))
        .applyTo(config);
    return new HikariDataSource(config);
  }

  private static double load() {
    return java.lang.management.ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage();
  }

  private void line(String format, Object... arguments) {
    report.add(String.format(Locale.ROOT, format, arguments));
  }
}
