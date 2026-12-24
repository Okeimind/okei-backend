package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.db.Pitr;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyRepository;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyTombstoneRepository;
import io.github.okeimind.shared.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Restauração por PITR de verdade, com backup-base e WAL arquivado nas duas instâncias, para um
 * ponto nomeado antes da destruição. Cada caso usa um par novo de contêineres; a WORM fica num
 * diretório fora dos dois bancos, e nenhuma restauração a toca.
 *
 * <p>O dado de teste é o telefone de um signatário, cifrado com a subchave de campo e com o HMAC da
 * subchave da trilha no banco principal. O atacante do teste tem o banco principal, o keystore e o
 * KMS, e procura o telefone por força bruta com toda chave que consegue abrir.
 */
class DestructionRestoreIT {

  private static final String POINT = "before_purge";
  private static final int TRUE_PHONE = 4242;

  private static final MutableClock CLOCK =
      new MutableClock(Instant.parse("2026-12-12T21:00:00.250Z"), ZoneOffset.UTC);

  /** Estado preparado: chave destruída depois do ponto, irmãs antes e depois do backup-base. */
  private record Scenario(
      DestructionFixture fixture,
      Pitr mainPitr,
      Pitr keystorePitr,
      UUID destroyed,
      UUID beforeBase,
      UUID afterBase) {}

  private static Scenario prepare(
      PostgreSQLContainer main, PostgreSQLContainer keystore, Path directory) throws Exception {
    DestructionFixture fixture = DestructionFixture.start(main, keystore, directory);
    Pitr mainPitr = new Pitr(main);
    Pitr keystorePitr = new Pitr(keystore);
    KeyService keys = fixture.keyService(CLOCK);
    UUID account = UUID.randomUUID();
    UUID destroyed = keys.create(account, KeyEnvironment.PRODUCTION);
    UUID beforeBase = keys.create(account, KeyEnvironment.PRODUCTION);
    // Uma chave ou mais em cada uma das 16 partições, para conferir que as outras ficam iguais, e
    // uma segunda chave na partição da chave destruída, para a partição continuar com linha depois
    // da união; sem isso, o resultado dependeria do sorteio do key_ref.
    while (partitionsWithKeys(keystore, keystore.getJdbcUrl()) < 16
        || keysInThePartitionOf(keystore, keystore.getJdbcUrl(), destroyed) < 2) {
      keys.create(account, KeyEnvironment.SANDBOX);
    }
    try (Connection admin = fixture.main().admin()) {
      SignerDataProbe.createTable(admin);
      SignerDataProbe.insert(
          admin, destroyed, keys.subkeys(destroyed), SignerDataProbe.phone(TRUE_PHONE));
    }
    mainPitr.baseBackup();
    keystorePitr.baseBackup();
    UUID afterBase = keys.create(account, KeyEnvironment.PRODUCTION);
    try (Connection admin = fixture.main().admin()) {
      SignerDataProbe.insert(admin, afterBase, keys.subkeys(afterBase), SignerDataProbe.phone(7));
    }
    mainPitr.restorePoint(POINT);
    keystorePitr.restorePoint(POINT);
    fixture
        .destruction(keys)
        .destroy(
            destroyed,
            KeyEnvironment.PRODUCTION,
            DestructionReason.DATA_SUBJECT,
            CLOCK.instant(),
            null);
    mainPitr.archiveCurrentWal();
    keystorePitr.archiveCurrentWal();
    return new Scenario(fixture, mainPitr, keystorePitr, destroyed, beforeBase, afterBase);
  }

  @Test
  void mainRestoredToBeforeThePurgeBringsCiphertextAndHmacButNotTheKey(@TempDir Path directory)
      throws Exception {
    try (PostgreSQLContainer main = Pitr.archiving(MigratedPostgres.newContainer());
        PostgreSQLContainer keystore = Pitr.archiving(KeystorePostgres.newContainer())) {
      main.start();
      keystore.start();
      Scenario scenario = prepare(main, keystore, directory);
      DestructionFixture fixture = scenario.fixture();
      String restoredUrl = scenario.mainPitr().restore(POINT, "okei");
      DataSource restored = worker(fixture, restoredUrl);

      SignerDataProbe.Row current;
      try (Connection admin = fixture.main().admin()) {
        current = SignerDataProbe.read(admin, scenario.destroyed()).orElseThrow();
      }
      try (Connection admin = admin(main, restoredUrl)) {
        SignerDataProbe.Row back = SignerDataProbe.read(admin, scenario.destroyed()).orElseThrow();
        assertThat(back.hmac()).isEqualTo(current.hmac());
        assertThat(back.ciphertext()).isEqualTo(current.ciphertext());
        assertThat(SignerDataProbe.read(admin, scenario.afterBase()))
            .as("WAL reaplicado até o ponto")
            .isPresent();
        assertThat(tombstoneCount(admin, "public.signer_key_tombstone")).isZero();
      }
      KeyService reader = fixture.keyService(CLOCK);
      assertThatThrownBy(() -> reader.subkeys(scenario.destroyed()))
          .isInstanceOf(SignerKeyNotFoundException.class);
      List<SignerSubkeys> remaining =
          List.of(reader.subkeys(scenario.beforeBase()), reader.subkeys(scenario.afterBase()));
      assertThat(SignerDataProbe.decrypt(current, scenario.destroyed(), remaining.getFirst()))
          .isEmpty();
      assertThat(SignerDataProbe.bruteForce(current, remaining)).isEmpty();

      DestructionVerifier before = verifier(restored, fixture.keystoreApp(), fixture);
      DestructionVerifier.Report missing = before.verify();
      assertThat(missing.of(DestructionVerifier.Alert.DESTROYED_KEY_PRESENT)).isEmpty();
      assertThat(missing.of(DestructionVerifier.Alert.KEY_DESTRUCTION_INCOMPLETE))
          .containsExactly(scenario.destroyed());

      Map<String, Map<UUID, String>> keysBefore = keysByPartition(keystore, keystore.getJdbcUrl());
      TombstoneUnion.UnionReport report =
          new TombstoneUnion(destruction(reader, restored, fixture.keystoreApp(), fixture))
              .apply(new DestructionActor("operator", UUID.randomUUID(), null));

      assertThat(keysByPartition(keystore, keystore.getJdbcUrl()))
          .as("as chaves das 16 partições ficam iguais")
          .isEqualTo(keysBefore);
      assertThat(report.mainCompleted()).containsExactly(scenario.destroyed());
      assertThat(report.deletedFromKeystore()).isEmpty();
      assertThat(report.withoutSigner()).containsExactly(scenario.destroyed());
      try (Connection admin = admin(main, restoredUrl)) {
        assertThat(tombstoneCount(admin, "public.signer_key_tombstone")).isEqualTo(1);
      }
      assertThat(before.verify().passed()).isTrue();
    }
  }

  @Test
  void combinedRestoreBringsTheKeyBackAndOnlyTheWormTombstoneRemovesItAgain(@TempDir Path directory)
      throws Exception {
    try (PostgreSQLContainer main = Pitr.archiving(MigratedPostgres.newContainer());
        PostgreSQLContainer keystore = Pitr.archiving(KeystorePostgres.newContainer())) {
      main.start();
      keystore.start();
      Scenario scenario = prepare(main, keystore, directory);
      DestructionFixture fixture = scenario.fixture();
      String restoredMainUrl = scenario.mainPitr().restore(POINT, "okei");
      String restoredKeystoreUrl =
          scenario.keystorePitr().restore(POINT, KeystorePostgres.DATABASE);
      DataSource restoredMain = worker(fixture, restoredMainUrl);
      DataSource restoredKeystore = app(fixture, restoredKeystoreUrl);
      KeyService restoredKeys =
          new KeyService(new JdbcSignerKeyRepository(restoredKeystore), fixture.kms(), CLOCK);

      SignerDataProbe.Row row;
      try (Connection admin = admin(main, restoredMainUrl)) {
        row = SignerDataProbe.read(admin, scenario.destroyed()).orElseThrow();
        assertThat(tombstoneCount(admin, "public.signer_key_tombstone")).isZero();
      }
      try (Connection admin = admin(keystore, restoredKeystoreUrl)) {
        assertThat(tombstoneCount(admin, "tombstone_log")).isZero();
      }
      SignerSubkeys back = restoredKeys.subkeys(scenario.destroyed());
      assertThat(SignerDataProbe.decrypt(row, scenario.destroyed(), back))
          .contains(SignerDataProbe.phone(TRUE_PHONE));
      assertThat(SignerDataProbe.bruteForce(row, List.of(back)))
          .contains(SignerDataProbe.phone(TRUE_PHONE));

      DestructionVerifier verifier = verifier(restoredMain, restoredKeystore, fixture);
      assertThat(verifier.verify().of(DestructionVerifier.Alert.DESTROYED_KEY_PRESENT))
          .as("sem a união, o verificador aponta a chave")
          .containsExactly(scenario.destroyed());
      String home = partitionOf(keystore, restoredKeystoreUrl, scenario.destroyed());
      assertThat(home)
          .as("a chave volta à partição do hash dela")
          .isEqualTo(
              String.format(
                  "signer_key_p%02d",
                  remainderOf(keystore, restoredKeystoreUrl, scenario.destroyed())));
      Map<String, Map<UUID, String>> keysBefore = keysByPartition(keystore, restoredKeystoreUrl);
      byte[] beforeBaseWrapped = wrapped(keystore, restoredKeystoreUrl, scenario.beforeBase());
      byte[] afterBaseWrapped = wrapped(keystore, restoredKeystoreUrl, scenario.afterBase());

      TombstoneUnion.UnionReport report =
          new TombstoneUnion(destruction(restoredKeys, restoredMain, restoredKeystore, fixture))
              .apply(new DestructionActor("operator", UUID.randomUUID(), null));

      assertThat(report.deletedFromKeystore()).containsExactly(scenario.destroyed());
      assertThat(report.logCompleted()).containsExactly(scenario.destroyed());
      assertThat(report.mainCompleted()).containsExactly(scenario.destroyed());
      assertThat(report.wormCompleted()).isEmpty();
      assertThat(report.complete()).isTrue();
      try (Connection admin = admin(keystore, restoredKeystoreUrl)) {
        assertThat(tombstoneCount(admin, "tombstone_log")).isEqualTo(1);
      }
      Map<String, Map<UUID, String>> keysAfter = keysByPartition(keystore, restoredKeystoreUrl);
      assertThat(keysAfter.getOrDefault(home, Map.of())).doesNotContainKey(scenario.destroyed());
      keysBefore.get(home).remove(scenario.destroyed());
      keysBefore.values().removeIf(Map::isEmpty);
      assertThat(keysAfter)
          .as("só a chave destruída sai; as outras 15 partições ficam iguais")
          .isEqualTo(keysBefore);
      assertThat(wrapped(keystore, restoredKeystoreUrl, scenario.beforeBase()))
          .isEqualTo(beforeBaseWrapped);
      assertThat(wrapped(keystore, restoredKeystoreUrl, scenario.afterBase()))
          .isEqualTo(afterBaseWrapped);
      assertThat(verifier.verify().passed()).isTrue();
      KeyService fresh =
          new KeyService(new JdbcSignerKeyRepository(restoredKeystore), fixture.kms(), CLOCK);
      assertThatThrownBy(() -> fresh.subkeys(scenario.destroyed()))
          .isInstanceOf(SignerKeyNotFoundException.class);
      assertThatThrownBy(() -> restoredKeys.subkeys(scenario.destroyed()))
          .as("a união retira a chave do cache da instância")
          .isInstanceOf(SignerKeyNotFoundException.class);
      assertThat(
              SignerDataProbe.bruteForce(
                  row,
                  List.of(
                      fresh.subkeys(scenario.beforeBase()), fresh.subkeys(scenario.afterBase()))))
          .isEmpty();
    }
  }

  // Apoio

  private static KeyDestruction destruction(
      KeyService keys, DataSource main, DataSource keystore, DestructionFixture fixture) {
    return new KeyDestruction(
        keys,
        new JdbcSignerKeyRepository(keystore),
        new JdbcSignerKeyTombstoneRepository(main),
        fixture.worm(),
        main,
        DestructionScopeResolver.NONE,
        KeyDestructionHook.NONE);
  }

  private static DestructionVerifier verifier(
      DataSource main, DataSource keystore, DestructionFixture fixture) {
    return new DestructionVerifier(
        new JdbcSignerKeyRepository(keystore),
        new JdbcSignerKeyTombstoneRepository(main),
        fixture.worm(),
        new SimpleMeterRegistry(),
        CLOCK,
        List.of());
  }

  private static DataSource worker(DestructionFixture fixture, String url) throws SQLException {
    PGSimpleDataSource dataSource = new PGSimpleDataSource();
    dataSource.setUrl(url);
    dataSource.setUser("app_worker");
    dataSource.setPassword(fixture.main().passwordOf("app_worker"));
    return dataSource;
  }

  private static DataSource app(DestructionFixture fixture, String url) throws SQLException {
    PGSimpleDataSource dataSource = new PGSimpleDataSource();
    dataSource.setUrl(url);
    dataSource.setUser("ks_app");
    dataSource.setPassword(fixture.keystore().passwordOf("ks_app"));
    return dataSource;
  }

  private static Connection admin(PostgreSQLContainer container, String url) throws SQLException {
    return DriverManager.getConnection(url, container.getUsername(), container.getPassword());
  }

  private static long tombstoneCount(Connection admin, String table) throws SQLException {
    try (ResultSet result = admin.createStatement().executeQuery("SELECT count(*) FROM " + table)) {
      result.next();
      return result.getLong(1);
    }
  }

  /** Chaves na partição em que a chave dada está. */
  private static int keysInThePartitionOf(PostgreSQLContainer keystore, String url, UUID keyRef)
      throws SQLException {
    try (Connection admin = admin(keystore, url);
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT count(*) FROM signer_key k WHERE k.tableoid ="
                    + " (SELECT tableoid FROM signer_key WHERE key_ref = ?)")) {
      statement.setObject(1, keyRef);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getInt(1);
      }
    }
  }

  /** Partições com pelo menos uma chave. */
  private static int partitionsWithKeys(PostgreSQLContainer keystore, String url)
      throws SQLException {
    try (Connection admin = admin(keystore, url);
        ResultSet result =
            admin
                .createStatement()
                .executeQuery("SELECT count(DISTINCT tableoid) FROM signer_key")) {
      result.next();
      return result.getInt(1);
    }
  }

  /** {@code key_ref} e {@code wrapped_key} em hexadecimal, por partição. */
  private static Map<String, Map<UUID, String>> keysByPartition(
      PostgreSQLContainer keystore, String url) throws SQLException {
    Map<String, Map<UUID, String>> keys = new TreeMap<>();
    try (Connection admin = admin(keystore, url);
        ResultSet result =
            admin
                .createStatement()
                .executeQuery(
                    "SELECT tableoid::regclass::text, key_ref, encode(wrapped_key, 'hex')"
                        + " FROM signer_key")) {
      while (result.next()) {
        keys.computeIfAbsent(result.getString(1), name -> new TreeMap<>())
            .put(result.getObject(2, UUID.class), result.getString(3));
      }
    }
    return keys;
  }

  private static String partitionOf(PostgreSQLContainer keystore, String url, UUID keyRef)
      throws SQLException {
    try (Connection admin = admin(keystore, url);
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT tableoid::regclass::text FROM signer_key WHERE key_ref = ?")) {
      statement.setObject(1, keyRef);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getString(1);
      }
    }
  }

  private static int remainderOf(PostgreSQLContainer keystore, String url, UUID keyRef)
      throws SQLException {
    try (Connection admin = admin(keystore, url);
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT r FROM generate_series(0, 15) r"
                    + " WHERE satisfies_hash_partition('public.signer_key'::regclass, 16, r, ?)")) {
      statement.setObject(1, keyRef);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getInt(1);
      }
    }
  }

  private static byte[] wrapped(PostgreSQLContainer keystore, String url, UUID keyRef)
      throws SQLException {
    try (Connection admin = admin(keystore, url);
        PreparedStatement statement =
            admin.prepareStatement("SELECT wrapped_key FROM signer_key WHERE key_ref = ?")) {
      statement.setObject(1, keyRef);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getBytes(1);
      }
    }
  }
}
