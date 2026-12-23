package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyRepository;
import io.github.okeimind.privacy.internal.keys.KeystorePartitionVerifier;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite.Outcome;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite.Round;
import io.github.okeimind.privacy.internal.keys.KeystoreWalCycle;
import io.github.okeimind.shared.MutableClock;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Reescrita da {@code signer_key} uma partição por vez, pelo papel {@code ks_maintainer}: a trava
 * só na partição reescrita, a nova tentativa no mesmo dia, as versões que a reescrita não removeu,
 * a queda no meio da rodada e a chave destruída nos arquivos de cada partição, com o método do gate
 * (última tupla da página, {@code VACUUM} comum, busca dos 60 bytes, reescrita, busca de novo). Os
 * resultados que não são critério vão para {@code target/keystore-rewrite.txt}. Relógio simulado; a
 * reescrita nunca usa o relógio real em asserção de tempo.
 */
@Testcontainers
class KeystoreRewriteIT {

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  @TempDir static Path directory;

  private static KeystorePostgres keystore;
  private static KeystorePartitions partitions;
  private static DataSource app;
  private static DataSource maintainer;
  private static KmsPort kms;

  private static final Path REPORT = Path.of("target", "keystore-rewrite.txt");

  /** O valor do guia. A mutação que sobe o padrão deixa o teste de espera vermelho. */
  private static final Duration GUIDE_LOCK_TIMEOUT = Duration.ofMillis(500);

  private MutableClock clock;

  @BeforeAll
  static void start() throws Exception {
    keystore = KeystorePostgres.migrate(KEYSTORE);
    partitions = new KeystorePartitions(keystore);
    app = dataSource("ks_app");
    maintainer = dataSource("ks_maintainer");
    kms = TestMasterKeys.write(directory.resolve("kms")).kms();
    Files.createDirectories(REPORT.getParent());
    Files.writeString(REPORT, "");
  }

  @BeforeEach
  void freshState() {
    clock = new MutableClock(Instant.parse("2026-12-13T03:00:00.500Z"), ZoneOffset.UTC);
    admin(
        "UPDATE public.signer_key_rewrite SET last_success_at = NULL, last_attempt_at = NULL,"
            + " consecutive_failures = 0, last_error_code = NULL");
    admin(
        "UPDATE public.maintenance_run SET pending_since = NULL, succeeded_at = NULL, beat = 0"
            + " WHERE task = 'wal_cycle'");
  }

  @AfterEach
  void removeGates() {
    for (String name : KeystorePartitions.NAMES) {
      partitions.removeGate(name);
    }
  }

  private static DataSource dataSource(String role) throws SQLException {
    PGSimpleDataSource dataSource = new PGSimpleDataSource();
    dataSource.setUrl(keystore.jdbcUrl());
    dataSource.setUser(role);
    dataSource.setPassword(keystore.passwordOf(role));
    return dataSource;
  }

  private KeystoreRewrite rewrite(SimpleMeterRegistry registry) {
    return rewrite(registry, maintainer);
  }

  private KeystoreRewrite rewrite(SimpleMeterRegistry registry, DataSource source) {
    return new KeystoreRewrite(source, clock, registry, KeystoreRewrite.DEFAULT_LOCK_TIMEOUT);
  }

  /** A rodada sem o ciclo de WAL, para ver o pedido gravado antes de o ciclo atendê-lo. */
  private KeystoreRewrite rewriteWithoutCycle(SimpleMeterRegistry registry, DataSource source) {
    return new KeystoreRewrite(
        source,
        clock,
        registry,
        KeystoreRewrite.DEFAULT_LOCK_TIMEOUT,
        KeystoreRewrite.DEFAULT_RETRY_INTERVAL,
        KeystoreRewrite.DURATION_CEILING,
        null);
  }

  private KeyService keys() {
    return new KeyService(new JdbcSignerKeyRepository(app), kms, clock);
  }

  private static void record(String line) throws Exception {
    Files.writeString(REPORT, line + "\n", StandardOpenOption.APPEND);
  }

  // Chave destruída nos arquivos de cada partição

  @Test
  void destroyedKeyThatWasTheLastTupleOfThePageLeavesEveryPartitionAfterTheRound()
      throws Exception {
    KeyService keys = keys();
    fillEveryPartition(keys, 3);
    Map<String, UUID> destroyed = new LinkedHashMap<>();
    Map<String, byte[]> wrapped = new LinkedHashMap<>();
    Map<String, Long> before = partitions.relfilenodes();
    for (String name : KeystorePartitions.NAMES) {
      UUID last = partitions.lastTupleOfThePage(name);
      destroyed.put(name, last);
      wrapped.put(name, partitions.wrappedKey(last));
    }
    Set<UUID> kept = new TreeSet<>(allKeys());
    kept.removeAll(destroyed.values());
    destroyed.values().forEach(this::destroy);
    for (String name : KeystorePartitions.NAMES) {
      admin("VACUUM " + name);
    }
    StringBuilder line =
        new StringBuilder("busca dos 60 bytes depois do VACUUM comum, por partição:");
    for (String name : KeystorePartitions.NAMES) {
      boolean found = KeystorePartitions.contains(partitions.currentFile(name), wrapped.get(name));
      line.append(' ')
          .append(name.substring(name.length() - 2))
          .append(found ? "=achados" : "=não");
    }
    record(line.toString());

    Round round = rewrite(new SimpleMeterRegistry()).run();

    assertThat(round.allRewritten()).isTrue();
    assertThat(round.partitions()).hasSize(16);
    Map<String, Long> after = partitions.relfilenodes();
    for (String name : KeystorePartitions.NAMES) {
      assertThat(after.get(name)).as(name + " arquivo novo").isNotEqualTo(before.get(name));
      assertThat(partitions.partitionsContaining(wrapped.get(name))).as(name).isEmpty();
      assertThat(partitions.fileOf(name, before.get(name)))
          .as(name + " arquivo antigo")
          .satisfies(
              old -> assertThat(KeystorePartitions.contains(old, wrapped.get(name))).isFalse());
    }
    try (Connection admin = keystore.admin();
        Connection reader = app.getConnection()) {
      assertThat(KeystorePartitions.wrappedKeyStatistics(admin)).isZero();
      assertThat(KeystorePartitions.wrappedKeyStatistics(reader)).isZero();
    }
    KeyService fresh = keys();
    for (UUID keyRef : kept) {
      assertThat(fresh.subkeys(keyRef)).isNotNull();
    }
  }

  /**
   * A rodada que cai antes da última partição deixa os bytes só nela; as outras 15 ficam limpas. O
   * alerta dessa partição dispara depois de 24 h, e só o dela. Para a mutação que tira a última
   * partição da lista, a rodada seguinte também deixa os bytes, e o teste fica vermelho.
   */
  @Test
  void roundThatStopsBeforeTheLastPartitionLeavesTheBytesOnlyThereAndAlertsOnlyForIt()
      throws Exception {
    KeyService keys = keys();
    fillEveryPartition(keys, 2);
    assertThat(rewrite(new SimpleMeterRegistry()).run().allRewritten()).isTrue();
    clock.advance(Duration.ofHours(23));
    UUID first = partitions.lastTupleOfThePage(KeystorePartitions.name(0));
    UUID last = partitions.lastTupleOfThePage(KeystorePartitions.name(15));
    byte[] firstBytes = partitions.wrappedKey(first);
    byte[] lastBytes = partitions.wrappedKey(last);
    destroy(first);
    destroy(last);
    resetDeadTupleCounters();

    assertThatThrownBy(() -> rewrite(new SimpleMeterRegistry(), crashingAt(16)).run())
        .isInstanceOf(Crash.class);

    assertThat(partitions.partitionsContaining(firstBytes)).isEmpty();
    assertThat(partitions.partitionsContaining(lastBytes))
        .containsExactly(KeystorePartitions.name(15));

    clock.advance(Duration.ofHours(1));
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    Round late;
    try (Connection holder = holdAccessShare(15)) {
      late = rewrite(registry).run();
      holder.commit();
    }
    assertThat(late.overdue()).containsExactly("15");
    assertThat(late.outcome(15)).contains(Outcome.LOCK_TIMEOUT);
    assertThat(overdueFlag(registry, "15")).isEqualTo(1);
    assertThat(overdueFlag(registry, "3")).isZero();

    clock.advance(KeystoreRewrite.DEFAULT_RETRY_INTERVAL);
    resetDeadTupleCounters();
    assertThat(rewrite(new SimpleMeterRegistry()).run().outcome(15)).contains(Outcome.REWRITTEN);
    assertThat(partitions.partitionsContaining(lastBytes)).isEmpty();
  }

  /**
   * A estimativa de tupla morta do catálogo ({@code n_dead_tup}) não é contrato: o teste a zera de
   * propósito, e a reescrita continua tirando os bytes de toda partição.
   */
  @Test
  void rewriteDoesNotDependOnTheDeadTupleEstimateOfTheCatalog() throws Exception {
    KeyService keys = keys();
    fillEveryPartition(keys, 2);
    List<byte[]> destroyedBytes = new ArrayList<>();
    for (int remainder : List.of(1, 8, 14)) {
      UUID keyRef = partitions.lastTupleOfThePage(KeystorePartitions.name(remainder));
      destroyedBytes.add(partitions.wrappedKey(keyRef));
      destroy(keyRef);
    }
    resetDeadTupleCounters();

    Round round = rewrite(new SimpleMeterRegistry()).run();

    assertThat(round.allRewritten()).isTrue();
    for (byte[] bytes : destroyedBytes) {
      assertThat(partitions.partitionsContaining(bytes)).isEmpty();
    }
  }

  // Estatísticas do planejador

  /**
   * Ataque pelas estatísticas do planejador: depois de {@code ANALYZE} na pai e em cada partição,
   * da destruição e da rodada, o {@code ks_app} e o administrador não acham linha da {@code
   * wrapped_key} em {@code pg_stats}, e os arquivos de {@code pg_statistic} e do TOAST dela não têm
   * os 60 bytes.
   */
  @Test
  void destroyedKeyDoesNotSurviveInThePlannerStatisticsAfterAnalyzeAndTheRound() throws Exception {
    KeyService keys = keys();
    fillEveryPartition(keys, 2);
    UUID destroyed = keys.create(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    byte[] wrapped = partitions.wrappedKey(destroyed);
    admin("ANALYZE public.signer_key");
    for (String name : KeystorePartitions.NAMES) {
      admin("ANALYZE " + name);
    }
    admin("ANALYZE public.kek");

    destroy(destroyed);
    assertThat(rewrite(new SimpleMeterRegistry()).run().allRewritten()).isTrue();
    admin("CHECKPOINT");

    try (Connection reader = app.getConnection();
        Connection admin = keystore.admin()) {
      assertThat(KeystorePartitions.wrappedKeyStatistics(reader)).isZero();
      assertThat(KeystorePartitions.wrappedKeyStatistics(admin)).isZero();
    }
    assertThat(
            KeystorePartitions.contains(partitions.currentFile("pg_catalog.pg_statistic"), wrapped))
        .as("pg_statistic")
        .isFalse();
    assertThat(
            KeystorePartitions.contains(
                partitions.file(
                    query(
                        "SELECT pg_relation_filepath(reltoastrelid) FROM pg_class"
                            + " WHERE oid = 'pg_catalog.pg_statistic'::regclass")),
                wrapped))
        .as("TOAST de pg_statistic")
        .isFalse();
    assertThat(partitions.partitionsContaining(wrapped)).isEmpty();
  }

  @Test
  void roundFailsWithTheAlertWhenAPartitionHasPlannerStatisticsOnTheSecretColumn()
      throws Exception {
    fillEveryPartition(keys(), 1);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeystoreRewrite rewrite = rewrite(registry);
    Round round;
    try {
      admin("ALTER TABLE signer_key_p04 ALTER COLUMN wrapped_key SET STATISTICS 100");
      admin("ANALYZE signer_key_p04");
      round = rewrite.rewriteNow();
    } finally {
      admin("ALTER TABLE signer_key_p04 ALTER COLUMN wrapped_key SET STATISTICS 0");
      admin("SELECT pg_clear_attribute_stats('public', 'signer_key_p04', 'wrapped_key', false)");
    }

    assertThat(round.outcome(4)).contains(Outcome.SECRET_STATISTICS);
    assertThat(round.rewritten()).as("só a partição com estatística falha").hasSize(15);
    assertThat(round.findings())
        .contains(
            new KeystorePartitionVerifier.Finding("4", KeystorePartitionVerifier.Item.STATISTICS));
    assertThat(
            registry
                .get(KeystoreRewrite.STATISTICS_METRIC)
                .tags("partition", "4")
                .counter()
                .count())
        .isEqualTo(1);
    assertThat(rewrite.rewriteNow().allRewritten()).isTrue();
  }

  // Trava só na partição reescrita

  /**
   * Com a reescrita da partição 6 parada pela trava de teste logo depois de pegar a dela: a trava
   * exclusiva está só na partição 6, nos índices e no TOAST dela, e em nenhuma outra partição nem
   * na pai. A leitura de chave de outra partição (preparada e não preparada, sem cache) volta sem
   * esperar; a da partição 6 espera e devolve a chave certa quando a reescrita termina.
   */
  @Test
  void rewriteOfOnePartitionLocksOnlyThatPartitionAndOtherReadsDoNotWait() throws Exception {
    KeyService keys = keys();
    fillEveryPartition(keys, 2);
    String locked = KeystorePartitions.name(6);
    UUID inside = partitions.lastTupleOfThePage(locked);
    UUID outside = partitions.lastTupleOfThePage(KeystorePartitions.name(11));
    SignerSubkeys expected = keys().subkeys(inside);
    partitions.installGate(locked);

    CompletableFuture<Round> running;
    CompletableFuture<SignerSubkeys> waitingRead;
    try (Connection gate = partitions.closeGate()) {
      running = CompletableFuture.supplyAsync(() -> rewrite(new SimpleMeterRegistry()).run());
      partitions.awaitExclusiveLock(locked);

      List<String> exclusive = partitions.exclusiveLocksOfTheMaintainer();
      assertThat(exclusive).contains(locked).containsAll(partitions.indexesAndToastOf(locked));
      assertThat(exclusive).doesNotContain("signer_key");
      for (String other : KeystorePartitions.NAMES) {
        if (!other.equals(locked)) {
          assertThat(exclusive).as(other).noneMatch(relation -> relation.startsWith(other));
        }
      }

      long started = System.nanoTime();
      assertThat(keys().subkeys(outside)).isNotNull();
      assertThat(preparedReadsReturn(outside, 10)).isEqualTo(10);
      long other = System.nanoTime() - started;
      record(
          "leitura de outra partição durante a reescrita (1 simples e 10 preparadas): "
              + TimeUnit.NANOSECONDS.toMillis(other)
              + " ms");

      waitingRead = CompletableFuture.supplyAsync(() -> keys().subkeys(inside));
      Thread.sleep(300);
      assertThat(waitingRead).as("a leitura da partição reescrita espera").isNotDone();
      try (Statement statement = gate.createStatement()) {
        statement.execute("SELECT pg_advisory_unlock_all()");
      }
    }
    assertThat(running.get(60, TimeUnit.SECONDS).allRewritten()).isTrue();
    SignerSubkeys read = waitingRead.get(30, TimeUnit.SECONDS);
    assertThat(read.trailHmac()).isEqualTo(expected.trailHmac());
  }

  /** Leituras preparadas no servidor desde a primeira execução, com o plano em cache. */
  private static int preparedReadsReturn(UUID keyRef, int times) throws SQLException {
    PGSimpleDataSource source = new PGSimpleDataSource();
    source.setUrl(keystore.jdbcUrl());
    source.setUser("ks_app");
    source.setPassword(keystore.passwordOf("ks_app"));
    source.setPrepareThreshold(1);
    int found = 0;
    try (Connection connection = source.getConnection()) {
      try (Statement statement = connection.createStatement()) {
        statement.execute("SET lock_timeout = '2s'");
      }
      try (PreparedStatement read =
          connection.prepareStatement("SELECT wrapped_key FROM signer_key WHERE key_ref = ?")) {
        for (int i = 0; i < times; i++) {
          read.setObject(1, keyRef);
          try (ResultSet result = read.executeQuery()) {
            if (result.next()) {
              found++;
            }
          }
        }
      }
    }
    return found;
  }

  /**
   * Uma sessão segura {@code ACCESS SHARE} na partição 9: a reescrita dela falha pelo {@code
   * lock_timeout} do guia, as outras 15 terminam, e a leitura do {@code ks_app} na partição 9, que
   * entra na fila atrás da reescrita, espera no máximo perto do {@code lock_timeout}. Sem o {@code
   * lock_timeout}, a rodada fica pendurada até o limite do teste.
   */
  @Test
  void partitionThatLosesTheLockFailsByLockTimeoutWithoutStoppingTheOthers() throws Exception {
    KeyService keys = keys();
    fillEveryPartition(keys, 2);
    UUID inNine = partitions.lastTupleOfThePage(KeystorePartitions.name(9));
    assertThat(KeystoreRewrite.DEFAULT_LOCK_TIMEOUT).isEqualTo(GUIDE_LOCK_TIMEOUT);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();

    Round round;
    try (Connection holder = holdAccessShare(9)) {
      CompletableFuture<Round> running =
          CompletableFuture.supplyAsync(() -> rewrite(registry).run());
      long waited = 0;
      if (waitForLockWait(9)) {
        long started = System.nanoTime();
        assertThat(keys().subkeys(inNine)).isNotNull();
        waited = System.nanoTime() - started;
      }
      try {
        round = running.get(30, TimeUnit.SECONDS);
      } finally {
        holder.commit();
      }
      record(
          "leitura do ks_app na partição em espera da reescrita: "
              + TimeUnit.NANOSECONDS.toMillis(waited)
              + " ms (lock_timeout "
              + GUIDE_LOCK_TIMEOUT.toMillis()
              + " ms)");
      assertThat(Duration.ofNanos(waited)).isLessThan(GUIDE_LOCK_TIMEOUT.multipliedBy(10));
    }

    assertThat(round.outcome(9)).contains(Outcome.LOCK_TIMEOUT);
    assertThat(round.rewritten()).hasSize(15).doesNotContain(KeystorePartitions.name(9));
    assertThat(
            registry.get(KeystoreRewrite.FAILURES_METRIC).tags("partition", "9").counter().count())
        .isEqualTo(1);
    assertThat(registry.find(KeystoreRewrite.FAILURES_METRIC).tags("partition", "3").counter())
        .isNull();
  }

  // Partição presa em ACCESS EXCLUSIVE por outra sessão

  /**
   * O administrador segura a partição 11 em {@code ACCESS EXCLUSIVE}: a verificação e a lista de
   * partições leem o catálogo sem abrir a partição, a reescrita da 11 falha pelo {@code
   * lock_timeout} e as outras 15 terminam, dentro do limite do teste.
   */
  @Test
  void partitionHeldInAccessExclusiveFailsAloneAndTheRoundEnds() throws Exception {
    fillEveryPartition(keys(), 1);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    Round round;
    try (Connection holder = keystore.admin()) {
      holder.setAutoCommit(false);
      try (Statement statement = holder.createStatement()) {
        statement.execute("LOCK TABLE signer_key_p11 IN ACCESS EXCLUSIVE MODE");
      }
      CompletableFuture<Round> running =
          CompletableFuture.supplyAsync(() -> rewrite(registry).run());
      try {
        round = running.get(30, TimeUnit.SECONDS);
      } finally {
        holder.rollback();
      }
    }

    assertThat(round.verified()).as("a verificação concluiu sem esperar a partição").isTrue();
    assertThat(round.outcome(11)).contains(Outcome.LOCK_TIMEOUT);
    assertThat(round.rewritten()).hasSize(15).doesNotContain(KeystorePartitions.name(11));
    assertThat(round.findings()).isEmpty();
  }

  /**
   * Um {@code VACUUM FULL} que ficou no servidor depois da queda do worker (aqui parado pela trava
   * de teste) segura a partição 6: a rodada seguinte não espera por ele, a 6 falha pelo {@code
   * lock_timeout} e as outras 15 terminam.
   */
  @Test
  void orphanRewriteLeftOnTheServerDoesNotStopTheNextRound() throws Exception {
    fillEveryPartition(keys(), 1);
    String held = KeystorePartitions.name(6);
    partitions.installGate(held);
    Round round;
    CompletableFuture<Void> orphan;
    try (Connection gate = partitions.closeGate()) {
      orphan =
          CompletableFuture.runAsync(() -> {
            try (Connection connection = maintainer.getConnection();
                Statement statement = connection.createStatement()) {
              statement.execute("VACUUM (FULL) " + held);
            } catch (SQLException e) {
              throw new IllegalStateException("orphan rewrite failed", e);
            }
          });
      partitions.awaitExclusiveLock(held);
      CompletableFuture<Round> running =
          CompletableFuture.supplyAsync(() -> rewrite(new SimpleMeterRegistry()).run());
      try {
        round = running.get(30, TimeUnit.SECONDS);
      } finally {
        try (Statement statement = gate.createStatement()) {
          statement.execute("SELECT pg_advisory_unlock_all()");
        }
      }
    }
    orphan.get(60, TimeUnit.SECONDS);

    assertThat(round.verified()).isTrue();
    assertThat(round.outcome(6)).contains(Outcome.LOCK_TIMEOUT);
    assertThat(round.rewritten()).hasSize(15).doesNotContain(held);
  }

  // Nova tentativa no mesmo dia e alerta por partição

  @Test
  void partitionThatFailsThreeTimesIsRetriedTheSameDayAndTheOthersAreRewrittenOnce()
      throws Exception {
    fillEveryPartition(keys(), 1);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeystoreRewrite rewrite = rewrite(registry);
    Map<String, Integer> rewrites = new LinkedHashMap<>();
    Instant firstRound = clock.instant();

    try (Connection holder = holdAccessShare(9)) {
      for (int attempt = 0; attempt < 3; attempt++) {
        if (attempt > 0) {
          clock.advance(KeystoreRewrite.DEFAULT_RETRY_INTERVAL.minusSeconds(1));
          assertThat(rewrite.run().outcome(9))
              .as("antes do intervalo de nova tentativa")
              .contains(Outcome.SKIPPED);
          clock.advance(Duration.ofSeconds(1));
        }
        Round round = rewrite.run();
        assertThat(round.outcome(9)).contains(Outcome.LOCK_TIMEOUT);
        round.rewritten().forEach(name -> rewrites.merge(name, 1, Integer::sum));
      }
      holder.commit();
    }
    clock.advance(KeystoreRewrite.DEFAULT_RETRY_INTERVAL);
    Round fourth = rewrite.run();
    fourth.rewritten().forEach(name -> rewrites.merge(name, 1, Integer::sum));

    assertThat(fourth.outcome(9)).contains(Outcome.REWRITTEN);
    assertThat(fourth.rewritten()).containsExactly(KeystorePartitions.name(9));
    assertThat(rewrites).hasSize(16).allSatisfy((name, count) -> assertThat(count).isEqualTo(1));
    assertThat(Duration.between(firstRound, clock.instant())).isLessThan(Duration.ofHours(24));
    assertThat(
            registry.get(KeystoreRewrite.FAILURES_METRIC).tags("partition", "9").counter().count())
        .isEqualTo(3);
    assertThat(
            registry
                .get(KeystoreRewrite.LAST_SUCCESS_METRIC)
                .tags("partition", "9")
                .gauge()
                .value())
        .isEqualTo(clock.instant().getEpochSecond());
    assertThat(states().get(9)).isEqualTo("0 null");
  }

  /**
   * A partição 3 fica sem reescrita bem-sucedida por 24 h (relógio em microssegundos), as outras
   * são reescritas: o alerta dispara com o rótulo 3, e só com ele.
   */
  @Test
  void overdueAlertIsCountedPartitionByPartition() throws Exception {
    clock = new MutableClock(Instant.parse("2026-12-13T03:00:00.123456Z"), ZoneOffset.UTC);
    fillEveryPartition(keys(), 1);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeystoreRewrite rewrite = rewrite(registry);
    assertThat(rewrite.run().allRewritten()).isTrue();

    try (Connection holder = holdAccessShare(3)) {
      clock.advance(Duration.ofHours(23));
      Round almost = rewrite.run();
      assertThat(almost.outcome(3)).contains(Outcome.LOCK_TIMEOUT);
      assertThat(almost.rewritten()).hasSize(15);
      clock.advance(Duration.ofHours(1).minusNanos(1000));
      assertThat(rewrite.run().overdue()).as("24 h menos 1 µs").isEmpty();
      clock.advance(Duration.ofNanos(1000));
      Round late = rewrite.run();
      holder.commit();

      assertThat(late.overdue()).containsExactly("3");
    }
    assertThat(overdueFlag(registry, "3")).isEqualTo(1);
    for (int remainder = 0; remainder < 16; remainder++) {
      if (remainder != 3) {
        assertThat(overdueFlag(registry, Integer.toString(remainder))).isZero();
      }
    }
    assertThat(
            registry.get(KeystoreRewrite.OVERDUE_METRIC).tags("partition", "3").counter().count())
        .isEqualTo(1);
    assertThat(registry.find(KeystoreRewrite.OVERDUE_METRIC).tags("partition", "4").counter())
        .isNull();
  }

  @Test
  void overdueAlertSurvivesARestartOfTheWorker() throws Exception {
    fillEveryPartition(keys(), 1);
    assertThat(rewrite(new SimpleMeterRegistry()).run().allRewritten()).isTrue();
    long success = clock.instant().getEpochSecond();
    try (Connection holder = holdAccessShare(12)) {
      clock.advance(Duration.ofHours(24));
      SimpleMeterRegistry restarted = new SimpleMeterRegistry();
      Round round = rewrite(restarted).run();
      holder.commit();

      assertThat(round.overdue())
          .as("conta da reescrita gravada, não da subida")
          .containsExactly("12");
      assertThat(
              restarted
                  .get(KeystoreRewrite.LAST_SUCCESS_METRIC)
                  .tags("partition", "12")
                  .gauge()
                  .value())
          .isEqualTo(success);
    }
  }

  // Versões que a reescrita não removeu

  /**
   * Uma sessão segura o snapshot (lendo a {@code kek}) antes de duas chaves de partições diferentes
   * serem destruídas: a rodada termina com essas duas incompletas, os 60 bytes ainda nos arquivos
   * delas e as outras 14 completas; o relógio das duas não reinicia. Com a transação fechada, a
   * nova tentativa completa as duas e os bytes saem.
   */
  @Test
  void deadRowsThatCannotBeRemovedKeepTwoPartitionsIncompleteUntilTheRetry() throws Exception {
    KeyService keys = keys();
    fillEveryPartition(keys, 2);
    UUID inTwo = partitions.lastTupleOfThePage(KeystorePartitions.name(2));
    UUID inTen = partitions.lastTupleOfThePage(KeystorePartitions.name(10));
    byte[] twoBytes = partitions.wrappedKey(inTwo);
    byte[] tenBytes = partitions.wrappedKey(inTen);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeystoreRewrite rewrite = rewrite(registry);

    try (Connection reader = app.getConnection()) {
      reader.setAutoCommit(false);
      reader.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
      try (Statement statement = reader.createStatement();
          ResultSet result = statement.executeQuery("SELECT count(*) FROM kek")) {
        result.next();
      }
      destroy(inTwo);
      destroy(inTen);

      Round round = rewrite.run();

      assertThat(round.outcome(2)).contains(Outcome.DEAD_ROWS_KEPT);
      assertThat(round.outcome(10)).contains(Outcome.DEAD_ROWS_KEPT);
      assertThat(round.rewritten()).hasSize(14);
      assertThat(partitions.partitionsContaining(twoBytes))
          .containsExactly(KeystorePartitions.name(2));
      assertThat(partitions.partitionsContaining(tenBytes))
          .containsExactly(KeystorePartitions.name(10));
      assertThat(
              registry
                  .get(KeystoreRewrite.INCOMPLETE_METRIC)
                  .tags("partition", "2")
                  .counter()
                  .count())
          .isEqualTo(1);
      assertThat(
              registry
                  .get(KeystoreRewrite.DEAD_ROWS_METRIC)
                  .tags("partition", "10")
                  .counter()
                  .count())
          .isPositive();
      assertThat(states().get(2)).isEqualTo("1 dead_rows_kept");
      assertThat(lastSuccess(2)).as("o relógio das 24 h não reinicia").isNull();
      reader.commit();
    }

    clock.advance(KeystoreRewrite.DEFAULT_RETRY_INTERVAL);
    Round retry = rewrite.run();
    assertThat(retry.rewritten())
        .containsExactly(KeystorePartitions.name(2), KeystorePartitions.name(10));
    assertThat(partitions.partitionsContaining(twoBytes)).isEmpty();
    assertThat(partitions.partitionsContaining(tenBytes)).isEmpty();
  }

  // Queda no meio da rodada

  /**
   * O processo do job morre depois da partição 5: a execução seguinte, na instância nova e no mesmo
   * dia, reescreve só as 10 que faltam, e o instante da última reescrita de cada uma das 6 já
   * feitas sobrevive à queda. Se as que faltam ficam 24 h sem reescrita, o alerta é só delas.
   */
  @Test
  void crashAfterPartitionFiveMakesTheNextRunRewriteOnlyTheMissingPartitions() throws Exception {
    fillEveryPartition(keys(), 1);
    assertThat(rewrite(new SimpleMeterRegistry()).run().allRewritten()).isTrue();
    clock.advance(Duration.ofHours(23));

    assertThatThrownBy(() -> rewrite(new SimpleMeterRegistry(), crashingAt(7)).run())
        .isInstanceOf(Crash.class);
    Map<String, Long> afterCrash = partitions.relfilenodes();
    Instant crashDay = clock.instant();
    for (int remainder = 0; remainder <= 5; remainder++) {
      assertThat(lastSuccess(remainder)).as("resto " + remainder).isEqualTo(crashDay);
    }
    assertThat(lastSuccess(6)).isEqualTo(crashDay.minus(Duration.ofHours(23)));

    clock.advance(Duration.ofMinutes(31));
    Round next = rewrite(new SimpleMeterRegistry()).run();

    assertThat(next.rewritten()).containsExactlyElementsOf(KeystorePartitions.NAMES.subList(6, 16));
    Map<String, Long> afterNext = partitions.relfilenodes();
    for (String name : KeystorePartitions.NAMES.subList(0, 6)) {
      assertThat(afterNext.get(name)).as(name + " não refeita").isEqualTo(afterCrash.get(name));
    }
  }

  @Test
  void partitionsLeftByACrashAlertAfter24HoursAndOnlyThey() throws Exception {
    fillEveryPartition(keys(), 1);
    assertThat(rewrite(new SimpleMeterRegistry()).run().allRewritten()).isTrue();
    clock.advance(Duration.ofHours(23));
    assertThatThrownBy(() -> rewrite(new SimpleMeterRegistry(), crashingAt(7)).run())
        .isInstanceOf(Crash.class);

    clock.advance(Duration.ofHours(1));
    Round round;
    try (Connection holder = holdAccessShare(6, 7, 8, 9, 10, 11, 12, 13, 14, 15)) {
      round = rewrite(new SimpleMeterRegistry()).run();
      holder.commit();
    }
    assertThat(round.overdue())
        .containsExactlyInAnyOrder("6", "7", "8", "9", "10", "11", "12", "13", "14", "15");
  }

  /**
   * O servidor derruba a sessão do {@code VACUUM FULL} no meio da partição 2: a partição fica
   * intacta (mesmas linhas, mesmo arquivo, as chaves abrem), as outras seguem, e a nova tentativa
   * conclui.
   */
  @Test
  void serverKillingTheRewriteSessionLeavesThePartitionIntactAndTheRetryConcludes()
      throws Exception {
    KeyService keys = keys();
    fillEveryPartition(keys, 2);
    String killed = KeystorePartitions.name(2);
    List<UUID> inside = keysOf(killed);
    long before = partitions.relfilenode(killed);
    partitions.installGate(killed);

    Round round;
    try (Connection gate = partitions.closeGate()) {
      CompletableFuture<Round> running =
          CompletableFuture.supplyAsync(() -> rewrite(new SimpleMeterRegistry()).run());
      partitions.awaitExclusiveLock(killed);
      admin(
          "SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
              + " WHERE usename = 'ks_maintainer' AND query LIKE 'VACUUM%'");
      round = running.get(60, TimeUnit.SECONDS);
      try (Statement statement = gate.createStatement()) {
        statement.execute("SELECT pg_advisory_unlock_all()");
      }
    }
    partitions.removeGate(killed);

    assertThat(round.outcome(2)).contains(Outcome.FAILED);
    assertThat(round.rewritten()).hasSize(15);
    assertThat(partitions.relfilenode(killed)).isEqualTo(before);
    assertThat(keysOf(killed)).containsExactlyInAnyOrderElementsOf(inside);
    KeyService fresh = keys();
    for (UUID keyRef : inside) {
      assertThat(fresh.subkeys(keyRef)).isNotNull();
    }

    clock.advance(KeystoreRewrite.DEFAULT_RETRY_INTERVAL);
    Round retry = rewrite(new SimpleMeterRegistry()).run();
    assertThat(retry.rewritten()).containsExactly(killed);
  }

  // Pedido do ciclo de WAL no fim da rodada

  /**
   * Com uma partição pendente (sem a trava, pela sessão que segura a partição 7), a rodada termina
   * sem pedir o ciclo: {@code pending_since} fica nulo e o batimento não anda. Quando a nova
   * tentativa conclui a partição que faltava, a mesma transação grava {@code pending_since} no
   * instante do fim da rodada, e a execução seguinte faz o ciclo.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {"2026-12-13T03:00:00Z", "2026-12-13T03:00:00.500Z", "2026-12-13T03:00:00.123456Z"})
  void walCycleIsRequestedOnlyWhenTheLastPendingPartitionOfTheDaySucceeds(String start)
      throws Exception {
    clock.set(Instant.parse(start));
    fillEveryPartition(keys(), 1);

    Round round;
    try (Connection holder = holdAccessShare(7)) {
      round = rewrite(new SimpleMeterRegistry()).run();
      holder.commit();
    }
    assertThat(round.outcome(7)).contains(Outcome.LOCK_TIMEOUT);
    assertThat(round.rewritten()).hasSize(15);
    assertThat(round.walCycle().orElseThrow().outcome())
        .isEqualTo(KeystoreWalCycle.Outcome.NOT_PENDING);
    assertThat(walCycle("pending_since")).isNull();
    assertThat(walCycle("beat")).isEqualTo("0");

    clock.advance(KeystoreRewrite.DEFAULT_RETRY_INTERVAL);
    Round retry = rewriteWithoutCycle(new SimpleMeterRegistry(), maintainer).run();
    assertThat(retry.rewritten()).containsExactly(KeystorePartitions.name(7));
    Instant endOfRound = clock.instant();
    assertThat(walCyclePendingSince()).isEqualTo(endOfRound);

    clock.advance(Duration.ofMinutes(15));
    Round next = rewrite(new SimpleMeterRegistry()).run();
    assertThat(next.rewritten()).isEmpty();
    assertThat(next.walCycle().orElseThrow().outcome())
        .isEqualTo(KeystoreWalCycle.Outcome.COMPLETED);
    assertThat(walCycle("pending_since")).isNull();
    assertThat(Long.parseLong(walCycle("beat"))).isPositive();
  }

  /**
   * O processo morre entre a gravação do sucesso da última partição e a do pedido do ciclo: as duas
   * estão na mesma transação, e nenhuma fica. A execução seguinte reescreve só a partição que
   * faltou e grava o pedido.
   */
  @Test
  void crashBetweenTheLastSuccessAndTheCycleRequestKeepsBothOrNeither() throws Exception {
    fillEveryPartition(keys(), 1);
    Instant crashed = clock.instant();

    assertThatThrownBy(() -> rewrite(new SimpleMeterRegistry(), crashingOnCycleRequest(16)).run())
        .isInstanceOf(Crash.class);
    for (int remainder = 0; remainder < 15; remainder++) {
      assertThat(lastSuccess(remainder)).as("resto " + remainder).isEqualTo(crashed);
    }
    assertThat(lastSuccess(15)).as("o sucesso da última partição saiu com o pedido").isNull();
    assertThat(walCycle("pending_since")).isNull();

    clock.advance(Duration.ofMinutes(31));
    Round next = rewriteWithoutCycle(new SimpleMeterRegistry(), maintainer).run();
    assertThat(next.rewritten()).containsExactly(KeystorePartitions.name(15));
    assertThat(walCyclePendingSince()).isEqualTo(clock.instant());
  }

  private static String walCycle(String column) throws SQLException {
    return query("SELECT " + column + "::text FROM maintenance_run WHERE task = 'wal_cycle'");
  }

  private static Instant walCyclePendingSince() throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT pending_since FROM maintenance_run WHERE task = 'wal_cycle'")) {
      result.next();
      var timestamp = result.getTimestamp(1);
      return timestamp == null ? null : timestamp.toInstant();
    }
  }

  /** {@code ks_maintainer} que morre na gravação de número {@code n} do pedido do ciclo. */
  private static DataSource crashingOnCycleRequest(int n) {
    AtomicInteger requests = new AtomicInteger();
    return (DataSource)
        Proxy.newProxyInstance(
            KeystoreRewriteIT.class.getClassLoader(),
            new Class<?>[] {DataSource.class},
            (proxy, method, args) -> {
              Object result = invoke(maintainer, method, args);
              if (!(result instanceof Connection connection)) {
                return result;
              }
              return Proxy.newProxyInstance(
                  KeystoreRewriteIT.class.getClassLoader(),
                  new Class<?>[] {Connection.class},
                  (inner, call, values) -> {
                    Object made = invoke(connection, call, values);
                    if (made instanceof PreparedStatement prepared
                        && values[0] instanceof String sql
                        && sql.contains("SET pending_since")) {
                      return Proxy.newProxyInstance(
                          KeystoreRewriteIT.class.getClassLoader(),
                          new Class<?>[] {PreparedStatement.class},
                          (statement, execute, arguments) -> {
                            if (execute.getName().equals("executeUpdate")
                                && requests.incrementAndGet() == n) {
                              throw new Crash();
                            }
                            return invoke(prepared, execute, arguments);
                          });
                    }
                    return made;
                  });
            });
  }

  // Teto da duração

  @Test
  void durationCeilingIsFiveSecondsAndARewriteAboveItAlerts() throws Exception {
    assertThat(KeystoreRewrite.DURATION_CEILING).isEqualTo(Duration.ofSeconds(5));
    fillEveryPartition(keys(), 1);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    KeystoreRewrite strict =
        new KeystoreRewrite(
            maintainer,
            clock,
            registry,
            KeystoreRewrite.DEFAULT_LOCK_TIMEOUT,
            KeystoreRewrite.DEFAULT_RETRY_INTERVAL,
            Duration.ZERO);

    assertThat(strict.run().allRewritten()).isTrue();

    assertThat(registry.get(KeystoreRewrite.SLOW_METRIC).tags("partition", "0").counter().count())
        .isEqualTo(1);
    var timer = registry.get(KeystoreRewrite.DURATION_METRIC).tags("partition", "0").timer();
    assertThat(timer.count()).isEqualTo(1);
    assertThat(timer.takeSnapshot().histogramCounts())
        .anySatisfy(bucket ->
            assertThat(bucket.bucket(TimeUnit.SECONDS))
                .isEqualTo((double) KeystoreRewrite.DURATION_CEILING.toSeconds()));
  }

  @Test
  void sizePerKeyIsMeasuredWithTenThousandKeys() throws Exception {
    String database = "okei_keystore_size";
    keystore.executeAsAdmin("CREATE DATABASE " + database);
    String url = keystore.jdbcUrl().replace("/" + KeystorePostgres.DATABASE, "/" + database);
    org.flywaydb.core.Flyway.configure()
        .dataSource(url, KEYSTORE.getUsername(), KEYSTORE.getPassword())
        .locations("classpath:db/keystore")
        .load()
        .migrate();
    try (Connection admin =
            java.sql.DriverManager.getConnection(
                url, KEYSTORE.getUsername(), KEYSTORE.getPassword());
        Statement statement = admin.createStatement()) {
      statement.execute("INSERT INTO kek VALUES (1, decode(repeat('00', 60), 'hex'), now(), NULL)");
      statement.execute(
          "INSERT INTO signer_key SELECT gen_random_uuid(), gen_random_uuid(), 'production',"
              + " decode(md5(random()::text) || md5(random()::text) || md5(random()::text)"
              + " || substr(md5(random()::text), 1, 24), 'hex'), 1, now()"
              + " FROM generate_series(1, 10000)");
      statement.execute("VACUUM ANALYZE signer_key");
      try (ResultSet result =
          statement.executeQuery(
              "SELECT sum(pg_total_relation_size(relid)) / 10000.0"
                  + " FROM pg_partition_tree('signer_key')")) {
        result.next();
        double perKey = result.getDouble(1);
        record(
            "tamanho por chave com o índice, 10 mil chaves em 16 partições: "
                + String.format(java.util.Locale.ROOT, "%.1f", perKey)
                + " bytes");
        assertThat(perKey).isPositive();
      }
    }
  }

  // Apoio

  private void destroy(UUID keyRef) {
    new JdbcSignerKeyRepository(app)
        .destroy(new Tombstone(keyRef, clock.instant(), DestructionReason.RETENTION), () -> {});
  }

  /** Cria chaves até cada partição ter pelo menos {@code perPartition}. */
  private void fillEveryPartition(KeyService keys, int perPartition) throws SQLException {
    UUID account = UUID.randomUUID();
    while (minimumPerPartition() < perPartition) {
      for (int i = 0; i < 16; i++) {
        keys.create(account, KeyEnvironment.PRODUCTION);
      }
    }
  }

  private static int minimumPerPartition() throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT min(coalesce(n, 0)) FROM (SELECT p.relid,"
                    + " (SELECT count(*) FROM signer_key k WHERE k.tableoid = p.relid) n"
                    + " FROM pg_partition_tree('signer_key') p WHERE p.isleaf) counts")) {
      result.next();
      return result.getInt(1);
    }
  }

  private static List<UUID> allKeys() throws SQLException {
    List<UUID> keys = new ArrayList<>();
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery("SELECT key_ref FROM signer_key")) {
      while (result.next()) {
        keys.add(result.getObject(1, UUID.class));
      }
    }
    return keys;
  }

  private static List<UUID> keysOf(String partition) throws SQLException {
    List<UUID> keys = new ArrayList<>();
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery("SELECT key_ref FROM " + partition)) {
      while (result.next()) {
        keys.add(result.getObject(1, UUID.class));
      }
    }
    return keys;
  }

  /** Zera a estimativa de tupla morta de cada partição. */
  private static void resetDeadTupleCounters() {
    for (String name : KeystorePartitions.NAMES) {
      admin("SELECT pg_stat_reset_single_table_counters('" + name + "'::regclass)");
    }
  }

  /** Sessão do {@code ks_app} em transação, com {@code ACCESS SHARE} nas partições pedidas. */
  private static Connection holdAccessShare(int... remainders) throws SQLException {
    Connection holder = app.getConnection();
    holder.setAutoCommit(false);
    try (Statement statement = holder.createStatement()) {
      for (int remainder : remainders) {
        statement
            .executeQuery(
                "SELECT 1 FROM signer_key WHERE key_ref = '" + partitions.keyRefIn(remainder) + "'")
            .close();
      }
    }
    return holder;
  }

  /** Espera a reescrita da partição entrar na fila da trava; false se não entrou em 30 s. */
  private static boolean waitForLockWait(int remainder) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (System.nanoTime() < deadline) {
      try (Connection admin = keystore.admin();
          Statement statement = admin.createStatement();
          ResultSet result =
              statement.executeQuery(
                  "SELECT count(*) FROM pg_stat_activity WHERE usename = 'ks_maintainer'"
                      + " AND wait_event_type = 'Lock' AND query LIKE '%"
                      + KeystorePartitions.name(remainder)
                      + "%'")) {
        result.next();
        if (result.getInt(1) > 0) {
          return true;
        }
      }
      Thread.sleep(5);
    }
    return false;
  }

  private static double overdueFlag(SimpleMeterRegistry registry, String partition) {
    return registry
        .get(KeystoreRewrite.OVERDUE_FLAG_METRIC)
        .tags(Tags.of("partition", partition))
        .gauge()
        .value();
  }

  /** Falhas e último código, por resto. */
  private static Map<Integer, String> states() throws SQLException {
    Map<Integer, String> states = new LinkedHashMap<>();
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT partition_remainder, consecutive_failures, last_error_code"
                    + " FROM signer_key_rewrite ORDER BY 1")) {
      while (result.next()) {
        states.put(result.getInt(1), result.getInt(2) + " " + result.getString(3));
      }
    }
    return states;
  }

  private static Instant lastSuccess(int remainder) throws SQLException {
    try (Connection admin = keystore.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT last_success_at FROM signer_key_rewrite WHERE partition_remainder = ?")) {
      statement.setInt(1, remainder);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        var timestamp = result.getTimestamp(1);
        return timestamp == null ? null : timestamp.toInstant();
      }
    }
  }

  private static String query(String sql) throws SQLException {
    try (Connection admin = keystore.admin();
        Statement statement = admin.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      result.next();
      return result.getString(1);
    }
  }

  private static void admin(String sql) {
    keystore.executeAsAdmin(sql);
  }

  /** Queda do processo: um {@link Error}, que o job não trata. */
  static final class Crash extends Error {
    private static final long serialVersionUID = 1L;

    Crash() {
      super("process died");
    }
  }

  /** {@code ks_maintainer} que morre no {@code VACUUM} de número {@code n} da rodada. */
  private static DataSource crashingAt(int n) {
    AtomicInteger vacuums = new AtomicInteger();
    return (DataSource)
        Proxy.newProxyInstance(
            KeystoreRewriteIT.class.getClassLoader(),
            new Class<?>[] {DataSource.class},
            (proxy, method, args) -> {
              Object result = invoke(maintainer, method, args);
              if (result instanceof Connection connection) {
                return crashingConnection(connection, vacuums, n);
              }
              return result;
            });
  }

  private static Connection crashingConnection(
      Connection connection, AtomicInteger vacuums, int n) {
    return (Connection)
        Proxy.newProxyInstance(
            KeystoreRewriteIT.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
              Object result = invoke(connection, method, args);
              if (result instanceof Statement statement && !(result instanceof PreparedStatement)) {
                return Proxy.newProxyInstance(
                    KeystoreRewriteIT.class.getClassLoader(),
                    new Class<?>[] {Statement.class},
                    (inner, call, values) -> {
                      if (call.getName().equals("execute")
                          && values != null
                          && values[0] instanceof String sql
                          && sql.startsWith("VACUUM")
                          && vacuums.incrementAndGet() == n) {
                        throw new Crash();
                      }
                      return invoke(statement, call, values);
                    });
              }
              return result;
            });
  }

  private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args)
      throws Throwable {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException e) {
      throw e.getCause();
    }
  }
}
