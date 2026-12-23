package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Medição do tempo de bloqueio da reescrita por partição, com volume dado por {@code
 * okei.keystore.load.rows} (padrão pequeno; 1 milhão e 10 milhões na medição registrada no guia). A
 * carga é feita pelo dono com {@code generate_series}, distribuída pelo hash, num {@code
 * postgres:18} com a configuração do Compose, inclusive {@code fsync} ligado. Três repetições: em
 * cada uma, cada partição é reescrita com o comando do job ({@code VACUUM (FULL, VERBOSE)} pelo
 * {@code ks_maintainer}, com o {@code lock_timeout} do guia), enquanto uma leitura de chave da
 * própria partição espera a trava e leituras das outras 15 medem a latência. O resultado vai para
 * {@code target/keystore-rewrite-load.txt}. Os tempos são registro, nunca critério do teste; o teto
 * ({@value #CEILING_TEXT}) é conferido contra o registro na revisão.
 *
 * <p>O servidor roda com o {@code max_wal_size} de {@value #MAX_WAL_SIZE}, o do keystore
 * gerenciado, e o teste confere isso: com ele, a rodada de 10 milhões tem checkpoints dentro, e o
 * registro traz quantos.
 */
@Testcontainers
class KeystoreRewriteLoadIT {

  static final String CEILING_TEXT =
      "5 s de ACCESS EXCLUSIVE por partição com 10 milhões de chaves";

  /**
   * O contêiner padrão do Testcontainers sobe o servidor com {@code -c fsync=off}, que tira a
   * espera de disco da reescrita. A medição sobe só {@code postgres}, com os padrões duráveis do
   * Compose ({@code fsync}, {@code synchronous_commit} e {@code full_page_writes} ligados), e
   * confere isso.
   */
  @Container
  private static final PostgreSQLContainer KEYSTORE =
      KeystorePostgres.newContainer().withCommand("postgres");

  /** O {@code max_wal_size} do keystore gerenciado, como o {@code SHOW} o escreve. */
  static final String MAX_WAL_SIZE = "256MB";

  private static final Path REPORT = Path.of("target", "keystore-rewrite-load.txt");
  private static final int REPETITIONS = 3;
  private static final int READ_KEYS_PER_PARTITION = 40;

  private final List<String> report = new ArrayList<>();

  @Test
  void measuresTheExclusiveLockOfEachPartitionRewriteWithRealisticVolume() throws Exception {
    long rows = Long.getLong("okei.keystore.load.rows", 32_000L);
    KeystorePostgres keystore = KeystorePostgres.migrate(KEYSTORE);
    machine(keystore);
    line("linhas: %d (%d por partição em média)", rows, rows / 16);

    long loadStarted = System.nanoTime();
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement()) {
      statement.execute("INSERT INTO kek VALUES (1, decode(repeat('00', 60), 'hex'), now(), NULL)");
      long batch = 1_000_000L;
      for (long done = 0; done < rows; done += batch) {
        statement.execute(
            "INSERT INTO signer_key SELECT gen_random_uuid(), gen_random_uuid(), 'production',"
                + " decode(md5(random()::text) || md5(random()::text) || md5(random()::text)"
                + " || substr(md5(random()::text), 1, 24), 'hex'), 1, now()"
                + " FROM generate_series(1, "
                + Math.min(batch, rows - done)
                + ")");
      }
      // Sem isso, o autovacuum das linhas inseridas segura as partições logo depois da carga, e a
      // reescrita perde a trava pelo lock_timeout antes de o servidor cancelar o autovacuum.
      long analyzed = System.nanoTime();
      statement.execute("VACUUM (ANALYZE) signer_key");
      line(
          "VACUUM ANALYZE depois da carga: %d s",
          TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - analyzed));
      statement.execute("CHECKPOINT");
      try (ResultSet result = statement.executeQuery("SELECT count(*) FROM signer_key")) {
        result.next();
        assertThat(result.getLong(1)).isEqualTo(rows);
      }
    }
    line("carga: %d s", TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - loadStarted));
    line("tabela antes: %s", sizes(keystore, "signer_key"));

    Map<Integer, List<UUID>> keys = readKeys(keystore);
    line("linha de base sem reescrita: %s", latencies(baseline(keystore, keys)));

    Map<Integer, List<Long>> lockMillis = new TreeMap<>();
    Map<Integer, List<Long>> ownWaitMillis = new TreeMap<>();
    List<Long> otherLatencies = Collections.synchronizedList(new ArrayList<>());
    long roundWal = 0;
    for (int repetition = 1; repetition <= REPETITIONS; repetition++) {
      line("repetição %d; carga da máquina: %s", repetition, hostLoad());
      long roundCheckpoints = 0;
      for (int remainder = 0; remainder < 16; remainder++) {
        Measurement measured = rewrite(keystore, remainder, keys, otherLatencies);
        lockMillis.computeIfAbsent(remainder, r -> new ArrayList<>()).add(measured.lockMillis());
        ownWaitMillis.computeIfAbsent(remainder, r -> new ArrayList<>()).add(measured.ownWait());
        if (repetition == 1) {
          roundWal += measured.walBytes();
        }
        roundCheckpoints += measured.checkpoints();
        line(
            "  partição %02d: VACUUM FULL %d ms, trava vista em pg_locks %d ms, espera da leitura"
                + " da própria partição %d ms, WAL %d kB, checkpoints durante %d, antes %s, depois %s",
            remainder,
            measured.lockMillis(),
            measured.sampledLockMillis(),
            measured.ownWait(),
            measured.walBytes() / 1024,
            measured.checkpoints(),
            measured.before(),
            measured.after());
        assertThat(measured.rewritten()).as("partição " + remainder).isTrue();
      }
      line(
          "repetição %d: %d checkpoints durante a rodada; carga da máquina no fim: %s",
          repetition, roundCheckpoints, hostLoad());
    }
    List<Long> all = new ArrayList<>();
    lockMillis.values().forEach(all::addAll);
    line("VACUUM FULL por partição, 16 x %d: %s", REPETITIONS, summary(all));
    for (Map.Entry<Integer, List<Long>> entry : lockMillis.entrySet()) {
      line("  partição %02d: %s", entry.getKey(), summary(entry.getValue()));
    }
    List<Long> waits = new ArrayList<>();
    ownWaitMillis.values().forEach(waits::addAll);
    line("espera máxima da leitura da própria partição: %d ms", Collections.max(waits));
    line("outras 15 partições durante a reescrita: %s", latencies(otherLatencies));
    line("WAL da rodada inteira (repetição 1): %d MB", roundWal / (1024 * 1024));
    line("tabela depois: %s", sizes(keystore, "signer_key"));
    line("disco do PGDATA no fim: %s", disk(keystore));
    line(
        "teto declarado: %s (%d s no código)",
        CEILING_TEXT, KeystoreRewrite.DURATION_CEILING.toSeconds());
    Files.createDirectories(REPORT.getParent());
    Files.writeString(REPORT, String.join("\n", report) + "\n");
  }

  private record Measurement(
      long checkpoints,
      long lockMillis,
      long sampledLockMillis,
      long ownWait,
      long walBytes,
      String before,
      String after,
      boolean rewritten) {}

  /**
   * Reescreve uma partição com o comando do job e mede, ao mesmo tempo, a espera de uma leitura da
   * própria partição, a latência das outras 15 e a trava vista em {@code pg_locks}.
   */
  private Measurement rewrite(
      KeystorePostgres keystore, int remainder, Map<Integer, List<UUID>> keys, List<Long> others)
      throws Exception {
    String partition = KeystorePartitions.name(remainder);
    String before = sizes(keystore, partition);
    long filenode = filenode(keystore, partition);
    String lsnBefore = lsn(keystore);
    long checkpointsBefore = checkpoints(keystore);
    AtomicBoolean running = new AtomicBoolean(true);
    AtomicLong firstSeen = new AtomicLong();
    AtomicLong lastSeen = new AtomicLong();

    CompletableFuture<Void> sampler =
        CompletableFuture.runAsync(() -> sample(keystore, partition, running, firstSeen, lastSeen));
    CompletableFuture<Void> otherReads =
        CompletableFuture.runAsync(() -> readOthers(keystore, remainder, keys, running, others));
    CompletableFuture<Long> ownRead =
        CompletableFuture.supplyAsync(
            () -> readOwnOnceLocked(keystore, partition, keys, remainder, running));

    long started = System.nanoTime();
    int lockTimeouts = 0;
    while (true) {
      started = System.nanoTime();
      try (Connection maintainer = keystore.connectAs("ks_maintainer");
          Statement statement = maintainer.createStatement()) {
        statement.execute(
            "SET lock_timeout = '" + KeystoreRewrite.DEFAULT_LOCK_TIMEOUT.toMillis() + "ms'");
        statement.execute("VACUUM (FULL, VERBOSE) " + partition);
        break;
      } catch (SQLException e) {
        // Nova tentativa, como a do job; outra sessão (o autovacuum) segurava a partição.
        if (!"55P03".equals(e.getSQLState()) || ++lockTimeouts > 5) {
          throw e;
        }
      }
    }
    if (lockTimeouts > 0) {
      line(
          "  partição %02d: %d tentativas perderam a trava antes da medida",
          remainder, lockTimeouts);
    }
    long lockMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    running.set(false);
    long ownWait = ownRead.get(120, TimeUnit.SECONDS);
    sampler.get(30, TimeUnit.SECONDS);
    otherReads.get(30, TimeUnit.SECONDS);
    long sampled =
        firstSeen.get() == 0 ? 0 : TimeUnit.NANOSECONDS.toMillis(lastSeen.get() - firstSeen.get());
    return new Measurement(
        checkpoints(keystore) - checkpointsBefore,
        lockMillis,
        sampled,
        ownWait,
        walBetween(keystore, lsnBefore),
        before,
        sizes(keystore, partition),
        filenode(keystore, partition) != filenode);
  }

  /** Amostra {@code pg_locks} a cada milissegundo e guarda a primeira e a última vista da trava. */
  private static void sample(
      KeystorePostgres keystore,
      String partition,
      AtomicBoolean running,
      AtomicLong firstSeen,
      AtomicLong lastSeen) {
    try (Connection admin = keystore.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT count(*) FROM pg_locks WHERE relation = ?::regclass"
                    + " AND mode = 'AccessExclusiveLock' AND granted")) {
      statement.setString(1, partition);
      while (running.get()) {
        try (ResultSet result = statement.executeQuery()) {
          result.next();
          if (result.getInt(1) > 0) {
            long now = System.nanoTime();
            firstSeen.compareAndSet(0, now);
            lastSeen.set(now);
          }
        }
        Thread.sleep(1);
      }
    } catch (SQLException | InterruptedException e) {
      throw new IllegalStateException("lock sampler failed", e);
    }
  }

  /** Espera a reescrita pegar a trava e mede quanto uma leitura da partição espera. */
  private static long readOwnOnceLocked(
      KeystorePostgres keystore,
      String partition,
      Map<Integer, List<UUID>> keys,
      int remainder,
      AtomicBoolean running) {
    try (Connection app = keystore.app();
        Connection admin = keystore.admin();
        PreparedStatement locked =
            admin.prepareStatement(
                "SELECT count(*) FROM pg_locks WHERE relation = ?::regclass"
                    + " AND mode = 'AccessExclusiveLock' AND granted");
        PreparedStatement read =
            app.prepareStatement("SELECT wrapped_key FROM signer_key WHERE key_ref = ?")) {
      locked.setString(1, partition);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
      while (running.get() && System.nanoTime() < deadline) {
        try (ResultSet result = locked.executeQuery()) {
          result.next();
          if (result.getInt(1) > 0) {
            break;
          }
        }
      }
      read.setObject(1, keys.get(remainder).getFirst());
      long started = System.nanoTime();
      try (ResultSet result = read.executeQuery()) {
        assertThat(result.next()).isTrue();
      }
      return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    } catch (SQLException e) {
      throw new IllegalStateException("own partition read failed", e);
    }
  }

  private static void readOthers(
      KeystorePostgres keystore,
      int remainder,
      Map<Integer, List<UUID>> keys,
      AtomicBoolean running,
      List<Long> latencies) {
    try (Connection app = keystore.app();
        PreparedStatement read =
            app.prepareStatement("SELECT wrapped_key FROM signer_key WHERE key_ref = ?")) {
      while (running.get()) {
        int other = ThreadLocalRandom.current().nextInt(16);
        if (other == remainder) {
          continue;
        }
        List<UUID> candidates = keys.get(other);
        read.setObject(1, candidates.get(ThreadLocalRandom.current().nextInt(candidates.size())));
        long started = System.nanoTime();
        try (ResultSet result = read.executeQuery()) {
          result.next();
        }
        latencies.add(System.nanoTime() - started);
      }
    } catch (SQLException e) {
      throw new IllegalStateException("other partition reads failed", e);
    }
  }

  private static List<Long> baseline(KeystorePostgres keystore, Map<Integer, List<UUID>> keys)
      throws SQLException {
    List<Long> latencies = new ArrayList<>();
    try (Connection app = keystore.app();
        PreparedStatement read =
            app.prepareStatement("SELECT wrapped_key FROM signer_key WHERE key_ref = ?")) {
      for (int i = 0; i < 4000; i++) {
        List<UUID> candidates = keys.get(i % 16);
        read.setObject(1, candidates.get(i % candidates.size()));
        long started = System.nanoTime();
        try (ResultSet result = read.executeQuery()) {
          result.next();
        }
        latencies.add(System.nanoTime() - started);
      }
    }
    return latencies;
  }

  private static Map<Integer, List<UUID>> readKeys(KeystorePostgres keystore) throws SQLException {
    Map<Integer, List<UUID>> keys = new TreeMap<>();
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement()) {
      for (int remainder = 0; remainder < 16; remainder++) {
        List<UUID> list = new ArrayList<>();
        try (ResultSet result =
            statement.executeQuery(
                "SELECT key_ref FROM "
                    + KeystorePartitions.name(remainder)
                    + " LIMIT "
                    + READ_KEYS_PER_PARTITION)) {
          while (result.next()) {
            list.add(result.getObject(1, UUID.class));
          }
        }
        keys.put(remainder, list);
      }
    }
    return keys;
  }

  /** Média de carga do sistema e contêineres em execução, para ler os tempos com contexto. */
  private static String hostLoad() {
    java.lang.management.OperatingSystemMXBean os =
        java.lang.management.ManagementFactory.getOperatingSystemMXBean();
    return String.format(Locale.ROOT, "load average %.2f", os.getSystemLoadAverage());
  }

  private void machine(KeystorePostgres keystore) throws Exception {
    line(
        "máquina: %s %s, %d núcleos na JVM; Java %s",
        System.getProperty("os.name"),
        System.getProperty("os.arch"),
        Runtime.getRuntime().availableProcessors(),
        System.getProperty("java.version"));
    var container = keystore.container();
    line(
        "contêiner: %s núcleos, %s, disco do PGDATA: %s",
        container.execInContainer("nproc").getStdout().strip(),
        container.execInContainer("sh", "-c", "head -1 /proc/meminfo").getStdout().strip(),
        container
            .execInContainer("sh", "-c", "df -h /var/lib/postgresql | tail -1")
            .getStdout()
            .strip());
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT version(), current_setting('shared_buffers'),"
                    + " current_setting('max_wal_size'), current_setting('fsync'),"
                    + " current_setting('synchronous_commit'), current_setting('full_page_writes')")) {
      result.next();
      line(
          "servidor: %s; shared_buffers %s; max_wal_size %s; fsync %s; synchronous_commit %s;"
              + " full_page_writes %s",
          result.getString(1),
          result.getString(2),
          result.getString(3),
          result.getString(4),
          result.getString(5),
          result.getString(6));
      assertThat(result.getString(3))
          .as("medição com o max_wal_size do keystore gerenciado")
          .isEqualTo(MAX_WAL_SIZE);
      assertThat(result.getString(4)).as("medição com fsync ligado").isEqualTo("on");
      assertThat(result.getString(5)).isEqualTo("on");
      assertThat(result.getString(6)).isEqualTo("on");
    }
  }

  /** Uso do disco do PGDATA e tamanho do {@code pg_wal}, de dentro do contêiner. */
  private static String disk(KeystorePostgres keystore) throws Exception {
    var container = keystore.container();
    return container
            .execInContainer("sh", "-c", "df -h /var/lib/postgresql | tail -1")
            .getStdout()
            .strip()
        + "; pg_wal "
        + container
            .execInContainer(
                "sh",
                "-c",
                "du -sh $(find /var/lib/postgresql -maxdepth 4 -name pg_wal -type d | head -1)"
                    + " | cut -f1")
            .getStdout()
            .strip();
  }

  private static String sizes(KeystorePostgres keystore, String relation) throws SQLException {
    try (Connection admin = keystore.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT pg_size_pretty(sum(pg_table_size(relid))),"
                    + " pg_size_pretty(sum(pg_indexes_size(relid)))"
                    + " FROM pg_partition_tree(?::regclass)")) {
      statement.setString(1, relation);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return "tabela " + result.getString(1) + ", índice " + result.getString(2);
      }
    }
  }

  private static long filenode(KeystorePostgres keystore, String relation) throws SQLException {
    try (Connection admin = keystore.admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT pg_relation_filenode(?::regclass)")) {
      statement.setString(1, relation);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getLong(1);
      }
    }
  }

  /** Checkpoints feitos até agora (por tempo e pedidos, inclusive os de volume de WAL). */
  private static long checkpoints(KeystorePostgres keystore) throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery("SELECT num_timed + num_requested FROM pg_stat_checkpointer")) {
      result.next();
      return result.getLong(1);
    }
  }

  private static String lsn(KeystorePostgres keystore) throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery("SELECT pg_current_wal_lsn()::text")) {
      result.next();
      return result.getString(1);
    }
  }

  private static long walBetween(KeystorePostgres keystore, String before) throws SQLException {
    try (Connection admin = keystore.admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT pg_wal_lsn_diff(pg_current_wal_lsn(), ?::pg_lsn)")) {
      statement.setString(1, before);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getLong(1);
      }
    }
  }

  private static String summary(List<Long> millis) {
    List<Long> sorted = new ArrayList<>(millis);
    Collections.sort(sorted);
    return String.format(
        Locale.ROOT,
        "mínimo %d ms, mediana %d ms, máximo %d ms",
        sorted.getFirst(),
        sorted.get(sorted.size() / 2),
        sorted.getLast());
  }

  private static String latencies(List<Long> nanos) {
    List<Long> sorted;
    synchronized (nanos) {
      sorted = new ArrayList<>(nanos);
    }
    Collections.sort(sorted);
    if (sorted.isEmpty()) {
      return "sem leituras";
    }
    return String.format(
        Locale.ROOT,
        "%d leituras, p50 %.2f ms, p99 %.2f ms",
        sorted.size(),
        sorted.get(sorted.size() / 2) / 1e6,
        sorted.get(Math.min(sorted.size() - 1, (int) (sorted.size() * 0.99))) / 1e6);
  }

  private void line(String format, Object... arguments) {
    report.add(String.format(Locale.ROOT, format, arguments));
  }
}
