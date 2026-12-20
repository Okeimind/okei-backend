package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyRepository;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyTombstoneRepository;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite;
import io.github.okeimind.privacy.internal.keys.KeystoreRewrite.Round;
import io.github.okeimind.shared.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A {@code signer_key} particionada por hash de {@code key_ref}, com o banco principal, o keystore
 * e a WORM local: inserir, ler e destruir funcionam em cada uma das 16 partições, a leitura por
 * {@code key_ref} toca só a partição dele, a leitura preparada de outra partição não espera a
 * partição em reescrita, e a destruição de uma chave da partição em reescrita espera a trava e
 * conclui depois. As medições vão para {@code target/keystore-partition.txt}.
 */
@Testcontainers
class KeystorePartitionIT {

  @Container private static final PostgreSQLContainer MAIN = MigratedPostgres.newContainer();

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  @TempDir static Path directory;

  private static DestructionFixture fixture;
  private static KeystorePartitions partitions;
  private static DataSource maintainer;

  private static final Path REPORT = Path.of("target", "keystore-partition.txt");

  private static final MutableClock CLOCK =
      new MutableClock(Instant.parse("2026-12-13T03:00:00.500Z"), ZoneOffset.UTC);

  @BeforeAll
  static void start() throws Exception {
    fixture = DestructionFixture.start(MAIN, KEYSTORE, directory);
    partitions = new KeystorePartitions(fixture.keystore());
    maintainer = dataSource("ks_maintainer", null, 0);
    Files.createDirectories(REPORT.getParent());
    Files.writeString(REPORT, "");
    fillEveryPartition(2);
  }

  @AfterEach
  void removeGates() {
    for (String name : KeystorePartitions.NAMES) {
      partitions.removeGate(name);
    }
  }

  private static DataSource dataSource(String role, String options, int prepareThreshold)
      throws SQLException {
    PGSimpleDataSource dataSource = new PGSimpleDataSource();
    dataSource.setUrl(fixture.keystore().jdbcUrl());
    dataSource.setUser(role);
    dataSource.setPassword(fixture.keystore().passwordOf(role));
    if (options != null) {
      dataSource.setOptions(options);
    }
    if (prepareThreshold > 0) {
      dataSource.setPrepareThreshold(prepareThreshold);
    }
    return dataSource;
  }

  private static void record(String line) throws Exception {
    Files.writeString(REPORT, line + "\n", StandardOpenOption.APPEND);
  }

  // Inserir, ler e destruir em cada partição

  /**
   * Chaves geradas até cada partição ter pelo menos duas (conferido por {@code tableoid}), todas
   * lidas por um {@code KeyService} novo; uma destruída por partição pelos quatro passos: só as
   * destruídas deixam de abrir, e as lápides das três fontes existem.
   */
  @Test
  void everyPartitionHoldsKeysThatOpenAndOnlyTheDestroyedOnesStopOpening() throws Exception {
    Map<String, List<UUID>> byPartition = keysByPartition();
    assertThat(byPartition.keySet()).containsExactlyElementsOf(KeystorePartitions.NAMES);
    byPartition.values().forEach(keys -> assertThat(keys).hasSizeGreaterThanOrEqualTo(2));
    KeyService reader = fixture.keyService(CLOCK);
    for (List<UUID> keys : byPartition.values()) {
      for (UUID keyRef : keys) {
        assertThat(reader.subkeys(keyRef)).isNotNull();
      }
    }

    KeyService keys = fixture.keyService(CLOCK);
    KeyDestruction destruction = fixture.destruction(keys);
    Set<UUID> destroyed = new TreeSet<>();
    for (List<UUID> inPartition : byPartition.values()) {
      UUID keyRef = inPartition.getFirst();
      destruction.destroy(
          keyRef, KeyEnvironment.PRODUCTION, DestructionReason.RETENTION, CLOCK.instant(), null);
      destroyed.add(keyRef);
    }

    KeyService fresh = fixture.keyService(CLOCK);
    for (List<UUID> inPartition : byPartition.values()) {
      for (UUID keyRef : inPartition) {
        if (destroyed.contains(keyRef)) {
          assertThatThrownBy(() -> fresh.subkeys(keyRef))
              .isInstanceOf(SignerKeyNotFoundException.class);
          assertThat(state(keyRef)).isEqualTo("WML-");
        } else {
          assertThat(fresh.subkeys(keyRef)).isNotNull();
        }
      }
    }
    fillEveryPartition(2);
  }

  /**
   * A leitura por {@code key_ref} toca só a partição dele: o plano (simples e preparado, pelo
   * {@code ks_app}) só tem essa partição, e durante a leitura, numa transação, as travas da sessão
   * em {@code pg_locks} são só na pai, nessa partição e nos índices dela.
   */
  @Test
  void readByKeyRefTouchesOnlyItsPartition() throws Exception {
    UUID keyRef = keysByPartition().get(KeystorePartitions.name(5)).getFirst();
    String own = KeystorePartitions.name(5);
    try (Connection app = fixture.keystore().app()) {
      List<String> plain =
          plan(app, "EXPLAIN SELECT * FROM signer_key WHERE key_ref = '" + keyRef + "'");
      try (Statement statement = app.createStatement()) {
        statement.execute("PREPARE read_key(uuid) AS SELECT * FROM signer_key WHERE key_ref = $1");
      }
      List<String> prepared = new ArrayList<>();
      for (int execution = 0; execution < 8; execution++) {
        prepared = plan(app, "EXPLAIN EXECUTE read_key('" + keyRef + "')");
      }
      for (List<String> lines : List.of(plain, prepared)) {
        String text = String.join("\n", lines);
        assertThat(text).contains(own);
        for (String other : KeystorePartitions.NAMES) {
          if (!other.equals(own)) {
            assertThat(text).as(other).doesNotContain(other);
          }
        }
      }

      app.setAutoCommit(false);
      try (PreparedStatement read =
          app.prepareStatement("SELECT wrapped_key FROM signer_key WHERE key_ref = ?")) {
        read.setObject(1, keyRef);
        try (ResultSet result = read.executeQuery()) {
          assertThat(result.next()).isTrue();
        }
      }
      Set<String> locked = new TreeSet<>();
      try (Statement statement = app.createStatement();
          ResultSet result =
              statement.executeQuery(
                  "SELECT c.relname FROM pg_locks l JOIN pg_class c ON c.oid = l.relation"
                      + " WHERE l.pid = pg_backend_pid() AND c.relname LIKE 'signer\\_key%'")) {
        while (result.next()) {
          locked.add(result.getString(1));
        }
      }
      app.rollback();
      assertThat(locked).contains("signer_key", own);
      // A pai e o índice particionado dela, a partição e o índice dela; nenhuma outra partição.
      assertThat(locked)
          .allMatch(name ->
              name.equals("signer_key") || name.equals("signer_key_pkey") || name.startsWith(own));
    }
  }

  private static List<String> plan(Connection connection, String sql) throws SQLException {
    List<String> lines = new ArrayList<>();
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery(sql)) {
      while (result.next()) {
        lines.add(result.getString(1));
      }
    }
    return lines;
  }

  // Plano de comando preparado com uma partição em reescrita

  /**
   * A leitura preparada pelo {@code ks_app}, preparada no servidor desde a primeira execução e
   * repetida dez vezes, de uma chave de outra partição volta sem esperar enquanto a partição 4 é
   * reescrita. O mesmo comando com {@code plan_cache_mode = auto} passa ao plano genérico na sexta
   * execução, que trava todas as partições e espera a reescrita: é o motivo do {@code
   * force_custom_plan} do {@code ks_app}.
   */
  @Test
  void preparedReadOfAnotherPartitionDoesNotWaitForThePartitionBeingRewritten() throws Exception {
    String rewritten = KeystorePartitions.name(4);
    UUID other = keysByPartition().get(KeystorePartitions.name(12)).getFirst();
    partitions.installGate(rewritten);
    DataSource prepared = dataSource("ks_app", "-c lock_timeout=2s", 1);

    try (Connection gate = partitions.closeGate()) {
      CompletableFuture<Round> running =
          CompletableFuture.supplyAsync(() -> rewrite().rewriteNow());
      partitions.awaitExclusiveLock(rewritten);

      long started = System.nanoTime();
      assertThat(preparedReads(prepared, other, 10, null)).isEqualTo(10);
      record(
          "10 leituras preparadas de outra partição durante a reescrita, force_custom_plan: "
              + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
              + " ms");

      int beforeWaiting = preparedReads(prepared, other, 10, "auto");
      record(
          "mesmo comando com plan_cache_mode = auto: "
              + beforeWaiting
              + " execuções antes de esperar a partição em reescrita (plano genérico)");
      assertThat(beforeWaiting)
          .as("o plano genérico espera a partição em reescrita")
          .isLessThan(10);

      try (Statement statement = gate.createStatement()) {
        statement.execute("SELECT pg_advisory_unlock_all()");
      }
      assertThat(running.get(60, TimeUnit.SECONDS).allRewritten()).isTrue();
    }
  }

  /** Execuções que voltaram antes da primeira espera por trava. */
  private static int preparedReads(DataSource source, UUID keyRef, int times, String planCacheMode)
      throws SQLException {
    int found = 0;
    try (Connection connection = source.getConnection()) {
      if (planCacheMode != null) {
        try (Statement statement = connection.createStatement()) {
          statement.execute("SET plan_cache_mode = " + planCacheMode);
        }
      }
      try (PreparedStatement read =
          connection.prepareStatement("SELECT wrapped_key FROM signer_key WHERE key_ref = ?")) {
        for (int i = 0; i < times; i++) {
          read.setObject(1, keyRef);
          try (ResultSet result = read.executeQuery()) {
            if (result.next()) {
              found++;
            }
          } catch (SQLException e) {
            if ("55P03".equals(e.getSQLState())) {
              return found;
            }
            throw e;
          }
        }
      }
    }
    return found;
  }

  // Destruição durante a reescrita da partição

  /**
   * A destruição de uma chave da partição em reescrita espera a trava; passado o prazo, sai com a
   * exceção tipada do keystore, no estado admitido (lápide na WORM e no principal, chave ainda no
   * keystore), e a repetição conclui depois da reescrita. A destruição de uma chave de outra
   * partição durante a mesma reescrita conclui sem esperar.
   */
  @Test
  void destructionInThePartitionBeingRewrittenWaitsAndTheRepetitionConcludesAfterIt()
      throws Exception {
    String rewritten = KeystorePartitions.name(8);
    UUID inside = keysByPartition().get(rewritten).getFirst();
    UUID outside = keysByPartition().get(KeystorePartitions.name(1)).getFirst();
    KeyService keys = fixture.keyService(CLOCK);
    DataSource shortWait = dataSource("ks_app", "-c lock_timeout=1s", 0);
    KeyDestruction impatient =
        new KeyDestruction(
            keys,
            new JdbcSignerKeyRepository(shortWait),
            new JdbcSignerKeyTombstoneRepository(fixture.worker()),
            fixture.worm(),
            fixture.worker(),
            DestructionScopeResolver.NONE,
            KeyDestructionHook.NONE);
    partitions.installGate(rewritten);

    try (Connection gate = partitions.closeGate()) {
      CompletableFuture<Round> running =
          CompletableFuture.supplyAsync(() -> rewrite().rewriteNow());
      partitions.awaitExclusiveLock(rewritten);

      impatient.destroy(
          outside, KeyEnvironment.PRODUCTION, DestructionReason.RETENTION, CLOCK.instant(), null);
      assertThat(state(outside)).isEqualTo("WML-");

      assertThatThrownBy(() ->
              impatient.destroy(
                  inside,
                  KeyEnvironment.PRODUCTION,
                  DestructionReason.RETENTION,
                  CLOCK.instant(),
                  null))
          .isInstanceOfSatisfying(
              KeystoreAccessException.class, e -> assertThat(e.sqlState()).isEqualTo("55P03"))
          .hasNoCause();

      try (Statement statement = gate.createStatement()) {
        statement.execute("SELECT pg_advisory_unlock_all()");
      }
      assertThat(running.get(60, TimeUnit.SECONDS).allRewritten()).isTrue();
    }
    // Conferido depois da reescrita: a consulta do administrador também esperaria a partição.
    assertThat(state(inside)).isEqualTo("WM-K");

    impatient.destroy(
        inside, KeyEnvironment.PRODUCTION, DestructionReason.RETENTION, CLOCK.instant(), null);
    assertThat(state(inside)).isEqualTo("WML-");
    assertThatThrownBy(() -> fixture.keyService(CLOCK).subkeys(inside))
        .isInstanceOf(SignerKeyNotFoundException.class);
    fillEveryPartition(2);
  }

  // Apoio

  private static KeystoreRewrite rewrite() {
    return new KeystoreRewrite(
        maintainer, CLOCK, new SimpleMeterRegistry(), KeystoreRewrite.DEFAULT_LOCK_TIMEOUT);
  }

  private static String state(UUID keyRef) throws SQLException {
    return (fixture.wormObject(KeyEnvironment.PRODUCTION, keyRef).isPresent() ? "W" : "-")
        + (fixture.mainTombstone(keyRef).isPresent() ? "M" : "-")
        + (fixture.logTombstone(keyRef).isPresent() ? "L" : "-")
        + (fixture.keyPresent(keyRef) ? "K" : "-");
  }

  /** Cria chaves até cada partição ter pelo menos {@code perPartition}. */
  private static void fillEveryPartition(int perPartition) throws SQLException {
    KeyService keys = fixture.keyService(CLOCK);
    UUID account = UUID.randomUUID();
    while (keysByPartition().values().stream().mapToInt(List::size).min().orElse(0) < perPartition
        || keysByPartition().size() < 16) {
      for (int i = 0; i < 16; i++) {
        keys.create(account, KeyEnvironment.PRODUCTION);
      }
    }
  }

  /** Chaves por partição, pelo {@code tableoid}. */
  private static Map<String, List<UUID>> keysByPartition() throws SQLException {
    Map<String, List<UUID>> keys = new LinkedHashMap<>();
    try (Connection admin = fixture.keystore().admin();
        Statement statement = admin.createStatement();
        ResultSet result =
            statement.executeQuery(
                "SELECT tableoid::regclass::text, key_ref FROM signer_key"
                    + " ORDER BY 1, created_at, key_ref")) {
      while (result.next()) {
        keys.computeIfAbsent(result.getString(1), name -> new ArrayList<>())
            .add(result.getObject(2, UUID.class));
      }
    }
    return keys;
  }
}
