package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyRepository;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyTombstoneRepository;
import io.github.okeimind.privacy.internal.keys.WormTombstones;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.adapters.worm.LocalWormAdapter;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * União das lápides com uma fonte só sobrevivendo. A cópia "restaurada" de cada banco é um banco
 * novo do mesmo cluster criado com {@code TEMPLATE} antes da destruição; os casos com PITR de
 * verdade estão no {@code DestructionRestoreIT}. Cada fonte basta sozinha: a união apaga a chave do
 * keystore e completa as outras duas fontes, com o motivo e o instante da fonte que sobrou.
 */
@Testcontainers
class TombstoneUnionIT {

  @Container private static final PostgreSQLContainer MAIN = MigratedPostgres.newContainer();

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  @TempDir static Path directory;

  private static DestructionFixture fixture;

  private static final AtomicInteger COPIES = new AtomicInteger();

  private static final MutableClock CLOCK =
      new MutableClock(Instant.parse("2026-12-12T22:00:00.123456Z"), ZoneOffset.UTC);

  @BeforeAll
  static void start() throws SQLException {
    fixture = DestructionFixture.start(MAIN, KEYSTORE, directory);
  }

  /** Chave destruída depois das cópias "antes" dos dois bancos, com uma irmã que fica. */
  private record Case(
      UUID keyRef, UUID sibling, Tombstone tombstone, String mainBefore, String keystoreBefore) {}

  private static Case destroyAfterCopies(DestructionReason reason) throws Exception {
    KeyService keys = fixture.keyService(CLOCK);
    UUID account = UUID.randomUUID();
    UUID keyRef = keys.create(account, KeyEnvironment.SANDBOX);
    UUID sibling = keys.create(account, KeyEnvironment.SANDBOX);
    int n = COPIES.incrementAndGet();
    String mainBefore = "okei_before_" + n;
    String keystoreBefore = "keystore_before_" + n;
    copy(MAIN, "okei", mainBefore);
    copy(KEYSTORE, KeystorePostgres.DATABASE, keystoreBefore);
    CLOCK.advance(Duration.ofMinutes(5));
    DestructionReport report =
        fixture
            .destruction(keys)
            .destroy(keyRef, KeyEnvironment.SANDBOX, reason, CLOCK.instant(), null);
    return new Case(keyRef, sibling, report.tombstone(), mainBefore, keystoreBefore);
  }

  private static TombstoneUnion union(DataSource main, DataSource keystore, WormPort worm) {
    return union(main, keystore, worm, DestructionScopeResolver.NONE);
  }

  private static TombstoneUnion union(
      DataSource main, DataSource keystore, WormPort worm, DestructionScopeResolver resolver) {
    KeyService keys = new KeyService(new JdbcSignerKeyRepository(keystore), fixture.kms(), CLOCK);
    return new TombstoneUnion(
        new KeyDestruction(
            keys,
            new JdbcSignerKeyRepository(keystore),
            new JdbcSignerKeyTombstoneRepository(main),
            worm,
            main,
            resolver,
            KeyDestructionHook.NONE));
  }

  // (c) só a lápide do principal sobrevive

  @Test
  void onlyTheMainTombstoneSurvivesAndTheUnionRemovesTheKeyAndCompletesTheOthers(
      @TempDir Path emptyWorm) throws Exception {
    Case c = destroyAfterCopies(DestructionReason.CONTROLLER);
    DataSource keystoreBefore = app(c.keystoreBefore());
    WormPort worm = new LocalWormAdapter(emptyWorm);
    assertThat(keyPresent(c.keystoreBefore(), c.keyRef())).isTrue();

    TombstoneUnion.UnionReport report = union(fixture.worker(), keystoreBefore, worm).apply(null);

    assertThat(report.union()).containsEntry(c.keyRef(), c.tombstone());
    assertThat(report.deletedFromKeystore()).containsExactly(c.keyRef());
    assertThat(report.logCompleted()).contains(c.keyRef());
    assertThat(report.wormCompleted()).contains(c.keyRef());
    assertThat(report.mainCompleted()).doesNotContain(c.keyRef());
    assertThat(keyPresent(c.keystoreBefore(), c.keyRef())).isFalse();
    assertThat(keyPresent(c.keystoreBefore(), c.sibling())).isTrue();
    assertThat(logTombstone(c.keystoreBefore(), c.keyRef())).contains(c.tombstone());
    assertThat(wormTombstone(worm, c.keyRef())).contains(c.tombstone());
    assertThat(verifier(fixture.worker(), keystoreBefore, worm).verify().findings().values())
        .as("a chave do caso fica completa nas três fontes")
        .noneMatch(keyRefs -> keyRefs.contains(c.keyRef()));
  }

  // (d) só o tombstone_log sobrevive

  @Test
  void onlyTheTombstoneLogSurvivesAndRebuildsTheReasonInTheOtherTwo(@TempDir Path emptyWorm)
      throws Exception {
    Case c = destroyAfterCopies(DestructionReason.DATA_SUBJECT);
    DataSource mainBefore = worker(c.mainBefore());
    WormPort worm = new LocalWormAdapter(emptyWorm);
    // Restauração parcial de tabela: só a linha da chave volta, de uma cópia lógica anterior
    restoreKeyRow(c.keystoreBefore(), c.keyRef());
    assertThat(fixture.keyPresent(c.keyRef())).isTrue();
    assertThat(fixture.logTombstone(c.keyRef())).isPresent();

    TombstoneUnion.UnionReport report =
        union(mainBefore, fixture.keystoreApp(), worm, ref -> Optional.empty()).apply(null);

    assertThat(report.deletedFromKeystore()).containsExactly(c.keyRef());
    assertThat(report.mainCompleted()).contains(c.keyRef());
    assertThat(report.wormCompleted()).contains(c.keyRef());
    assertThat(report.withoutSigner()).contains(c.keyRef());
    assertThat(fixture.keyPresent(c.keyRef())).isFalse();
    assertThat(mainTombstone(c.mainBefore(), c.keyRef())).contains(c.tombstone());
    assertThat(wormTombstone(worm, c.keyRef())).contains(c.tombstone());
    assertThat(c.tombstone().reason()).isEqualTo(DestructionReason.DATA_SUBJECT);
    assertThat(fixture.keyService(CLOCK).subkeys(c.sibling())).isNotNull();
  }

  // (e) só a WORM sobrevive

  @Test
  void onlyTheWormSurvivesAndTheUnionRemovesTheRestoredKey() throws Exception {
    Case c = destroyAfterCopies(DestructionReason.RETENTION);
    DataSource mainBefore = worker(c.mainBefore());
    DataSource keystoreBefore = app(c.keystoreBefore());
    KeyService restored =
        new KeyService(new JdbcSignerKeyRepository(keystoreBefore), fixture.kms(), CLOCK);
    assertThat(restored.subkeys(c.keyRef())).as("a chave volta com a restauração").isNotNull();

    TombstoneUnion.UnionReport report =
        union(mainBefore, keystoreBefore, fixture.worm()).apply(null);

    assertThat(report.deletedFromKeystore()).containsExactly(c.keyRef());
    assertThat(report.logCompleted()).contains(c.keyRef());
    assertThat(report.mainCompleted()).contains(c.keyRef());
    assertThat(keyPresent(c.keystoreBefore(), c.keyRef())).isFalse();
    assertThat(logTombstone(c.keystoreBefore(), c.keyRef())).contains(c.tombstone());
    assertThat(mainTombstone(c.mainBefore(), c.keyRef())).contains(c.tombstone());
    assertThatThrownBy(() ->
            new KeyService(new JdbcSignerKeyRepository(keystoreBefore), fixture.kms(), CLOCK)
                .subkeys(c.keyRef()))
        .isInstanceOf(SignerKeyNotFoundException.class);
    assertThat(keyPresent(c.keystoreBefore(), c.sibling())).isTrue();
  }

  @Test
  void theOldestInstantWinsAndTheReasonComesFromTheWorm() {
    UUID keyRef = UUID.randomUUID();
    Instant early = Instant.parse("2026-12-12T08:00:00.100Z");
    Instant late = Instant.parse("2026-12-12T09:00:00.200Z");
    java.util.Map<UUID, WormTombstones.Stored> worm =
        java.util.Map.of(
            keyRef,
            new WormTombstones.Stored(
                KeyEnvironment.PRODUCTION,
                Optional.of(new Tombstone(keyRef, late, DestructionReason.DATA_SUBJECT)),
                1));
    java.util.Map<UUID, Tombstone> main =
        java.util.Map.of(keyRef, new Tombstone(keyRef, early, DestructionReason.RETENTION));

    assertThat(TombstoneUnion.merge(worm, main, java.util.Map.of()))
        .containsEntry(keyRef, new Tombstone(keyRef, early, DestructionReason.DATA_SUBJECT));
  }

  // Apoio

  private static DestructionVerifier verifier(DataSource main, DataSource keystore, WormPort worm) {
    return new DestructionVerifier(
        new JdbcSignerKeyRepository(keystore),
        new JdbcSignerKeyTombstoneRepository(main),
        worm,
        new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
        CLOCK,
        java.util.List.of());
  }

  private static Optional<Tombstone> wormTombstone(WormPort worm, UUID keyRef) {
    return new WormTombstones(worm)
        .find(KeyEnvironment.SANDBOX, keyRef)
        .flatMap(WormTombstones.Stored::tombstone);
  }

  private static Optional<Tombstone> mainTombstone(String database, UUID keyRef)
      throws SQLException {
    return tombstone(MAIN, database, "public.signer_key_tombstone", keyRef);
  }

  private static Optional<Tombstone> logTombstone(String database, UUID keyRef)
      throws SQLException {
    return tombstone(KEYSTORE, database, "tombstone_log", keyRef);
  }

  private static Optional<Tombstone> tombstone(
      PostgreSQLContainer container, String database, String table, UUID keyRef)
      throws SQLException {
    try (Connection admin = admin(container, database);
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT destroyed_at, reason FROM " + table + " WHERE key_ref = ?")) {
      statement.setObject(1, keyRef);
      try (ResultSet result = statement.executeQuery()) {
        return result.next()
            ? Optional.of(
                new Tombstone(
                    keyRef,
                    result.getTimestamp(1).toInstant(),
                    DestructionReason.fromValue(result.getString(2))))
            : Optional.empty();
      }
    }
  }

  private static boolean keyPresent(String database, UUID keyRef) throws SQLException {
    try (Connection admin = admin(KEYSTORE, database);
        PreparedStatement statement =
            admin.prepareStatement("SELECT 1 FROM signer_key WHERE key_ref = ?")) {
      statement.setObject(1, keyRef);
      try (ResultSet result = statement.executeQuery()) {
        return result.next();
      }
    }
  }

  /** Devolve ao keystore atual a linha da chave tirada da cópia anterior, pelo administrador. */
  private static void restoreKeyRow(String copy, UUID keyRef) throws SQLException {
    try (Connection from = admin(KEYSTORE, copy);
        Connection to = admin(KEYSTORE, KeystorePostgres.DATABASE);
        PreparedStatement read =
            from.prepareStatement(
                "SELECT key_ref, account_id, environment, wrapped_key, kek_version, created_at"
                    + " FROM signer_key WHERE key_ref = ?");
        PreparedStatement write =
            to.prepareStatement("INSERT INTO signer_key VALUES (?, ?, ?, ?, ?, ?)")) {
      read.setObject(1, keyRef);
      try (ResultSet row = read.executeQuery()) {
        assertThat(row.next()).isTrue();
        for (int column = 1; column <= 6; column++) {
          write.setObject(column, row.getObject(column));
        }
      }
      write.executeUpdate();
    }
  }

  private static void copy(PostgreSQLContainer container, String source, String target)
      throws SQLException {
    try (Connection admin = admin(container, "postgres");
        Statement statement = admin.createStatement()) {
      statement.execute(
          "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '"
              + source
              + "' AND pid <> pg_backend_pid()");
      statement.execute("CREATE DATABASE " + target + " TEMPLATE " + source);
    }
  }

  private static DataSource worker(String database) throws SQLException {
    PGSimpleDataSource dataSource = new PGSimpleDataSource();
    dataSource.setUrl(url(MAIN, database));
    dataSource.setUser("app_worker");
    dataSource.setPassword(fixture.main().passwordOf("app_worker"));
    return dataSource;
  }

  private static DataSource app(String database) throws SQLException {
    PGSimpleDataSource dataSource = new PGSimpleDataSource();
    dataSource.setUrl(url(KEYSTORE, database));
    dataSource.setUser("ks_app");
    dataSource.setPassword(fixture.keystore().passwordOf("ks_app"));
    return dataSource;
  }

  private static Connection admin(PostgreSQLContainer container, String database)
      throws SQLException {
    return DriverManager.getConnection(
        url(container, database), container.getUsername(), container.getPassword());
  }

  private static String url(PostgreSQLContainer container, String database) {
    return "jdbc:postgresql://"
        + container.getHost()
        + ":"
        + container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)
        + "/"
        + database;
  }
}
