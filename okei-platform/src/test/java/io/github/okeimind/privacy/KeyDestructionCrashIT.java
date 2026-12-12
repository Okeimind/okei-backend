package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.adapters.worm.LocalWormAdapter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Queda logo depois de cada passo da destruição, com dois signatários da mesma conta por caso, e
 * quatro falhas reais: WORM só leitura, banco principal fora, keystore fora e conexão do keystore
 * derrubada pelo servidor antes do {@code COMMIT}. Em nenhum caso há chave apagada sem lápide na
 * WORM, e a outra chave da conta abre sempre.
 */
@Testcontainers
class KeyDestructionCrashIT {

  @Container private static final PostgreSQLContainer MAIN = MigratedPostgres.newContainer();

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  @TempDir static Path directory;

  private static DestructionFixture fixture;

  private static final MutableClock CLOCK =
      new MutableClock(Instant.parse("2026-12-12T20:00:00.500Z"), ZoneOffset.UTC);

  @BeforeAll
  static void start() throws SQLException {
    fixture = DestructionFixture.start(MAIN, KEYSTORE, directory);
  }

  /** Queda simulada logo depois do passo pedido, só para o {@code key_ref} alvo. */
  private static final class Crash extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  private static KeyDestruction.Probe crashAfter(KeyDestruction.Step step, UUID target) {
    return (current, keyRef) -> {
      if (current == step && keyRef.equals(target)) {
        throw new Crash();
      }
    };
  }

  private static KeyDestruction destruction(KeyService keys, KeyDestruction.Probe probe) {
    return fixture.destruction(
        keys, fixture.worm(), DestructionScopeResolver.NONE, KeyDestructionHook.NONE, probe);
  }

  /** Estado das três fontes e da chave, na ordem: WORM, principal, tombstone_log, chave. */
  private static String state(UUID keyRef) throws SQLException {
    return (fixture.wormObject(KeyEnvironment.PRODUCTION, keyRef).isPresent() ? "W" : "-")
        + (fixture.mainTombstone(keyRef).isPresent() ? "M" : "-")
        + (fixture.logTombstone(keyRef).isPresent() ? "L" : "-")
        + (fixture.keyPresent(keyRef) ? "K" : "-");
  }

  private static DestructionReport destroy(KeyDestruction destruction, UUID keyRef) {
    return destruction.destroy(
        keyRef, KeyEnvironment.PRODUCTION, DestructionReason.RETENTION, CLOCK.instant(), null);
  }

  // Quedas simuladas

  @ParameterizedTest(name = "queda depois de {0}")
  @EnumSource(KeyDestruction.Step.class)
  void crashAfterEachStepLeavesTheExpectedStateAndRepeatingCompletesIt(KeyDestruction.Step step)
      throws Exception {
    KeyService keys = fixture.keyService(CLOCK);
    UUID account = UUID.randomUUID();
    UUID first = keys.create(account, KeyEnvironment.PRODUCTION);
    UUID second = keys.create(account, KeyEnvironment.PRODUCTION);
    UUID bystander = keys.create(account, KeyEnvironment.PRODUCTION);

    for (UUID keyRef : new UUID[] {first, second}) {
      KeyDestruction crashing = destruction(keys, crashAfter(step, keyRef));
      assertThatThrownBy(() -> destroy(crashing, keyRef)).isInstanceOf(Crash.class);
    }

    String expected =
        switch (step) {
          case WORM_WRITTEN -> "W--K";
          case MAIN_COMMITTED, KEYSTORE_BEFORE_COMMIT -> "WM-K";
          case KEYSTORE_COMMITTED -> "WML-";
        };
    for (UUID keyRef : new UUID[] {first, second}) {
      String state = state(keyRef);
      assertThat(state).as(step + " " + keyRef).isEqualTo(expected);
      assertThat(!state.endsWith("K") && !state.startsWith("W"))
          .as("chave apagada sem lápide na WORM")
          .isFalse();
    }
    assertThat(fixture.keyService(CLOCK).subkeys(bystander)).isNotNull();

    KeyDestruction repeat = fixture.destruction(keys);
    for (UUID keyRef : new UUID[] {first, second}) {
      destroy(repeat, keyRef);
      assertThat(state(keyRef)).as("repetição " + step).isEqualTo("WML-");
    }
    assertThat(fixture.keyService(CLOCK).subkeys(bystander)).isNotNull();
  }

  @Test
  void crashAfterTheWormFollowedByTheUnionDeletesTheKeyAndTheCompletionWritesTheMain()
      throws Exception {
    KeyService keys = fixture.keyService(CLOCK);
    UUID account = UUID.randomUUID();
    UUID keyRef = keys.create(account, KeyEnvironment.PRODUCTION);
    UUID bystander = keys.create(account, KeyEnvironment.PRODUCTION);
    assertThatThrownBy(() ->
            destroy(
                destruction(keys, crashAfter(KeyDestruction.Step.WORM_WRITTEN, keyRef)), keyRef))
        .isInstanceOf(Crash.class);

    withDatabaseDown(
        MAIN,
        "okei",
        () -> {
          TombstoneUnion.UnionReport report =
              new TombstoneUnion(fixture.destruction(keys)).apply(DestructionActor.platform());
          assertThat(report.unavailableSources()).containsExactly("main");
          assertThat(report.mainPending()).contains(keyRef);
          assertThat(report.deletedFromKeystore()).contains(keyRef);
        });
    assertThat(state(keyRef)).as("chave apagada, principal sem lápide").isEqualTo("W-L-");

    TombstoneUnion.UnionReport completed =
        new TombstoneUnion(fixture.destruction(keys)).apply(DestructionActor.platform());
    assertThat(completed.mainCompleted()).contains(keyRef);
    assertThat(completed.complete()).isTrue();
    assertThat(state(keyRef)).isEqualTo("WML-");
    assertThat(fixture.keyService(CLOCK).subkeys(bystander)).isNotNull();
  }

  // Falhas reais

  @Test
  void readOnlyWormWritesNothing(@TempDir Path readOnly) throws Exception {
    KeyService keys = fixture.keyService(CLOCK);
    UUID keyRef = keys.create(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    Path worm = Files.createDirectories(readOnly.resolve("worm"));
    Files.setPosixFilePermissions(worm, PosixFilePermissions.fromString("r-x------"));
    try {
      KeyDestruction destruction =
          fixture.destruction(
              keys,
              new LocalWormAdapter(worm),
              DestructionScopeResolver.NONE,
              KeyDestructionHook.NONE,
              KeyDestruction.Probe.NONE);
      assertThatThrownBy(() -> destroy(destruction, keyRef))
          .isInstanceOf(KeyDestructionPendingException.class);
    } finally {
      Files.setPosixFilePermissions(worm, PosixFilePermissions.fromString("rwx------"));
    }
    assertThat(state(keyRef)).isEqualTo("---K");
    destroy(fixture.destruction(keys), keyRef);
    assertThat(state(keyRef)).isEqualTo("WML-");
  }

  @Test
  void mainDatabaseDownLeavesOnlyTheWormTombstone() throws Exception {
    KeyService keys = fixture.keyService(CLOCK);
    UUID account = UUID.randomUUID();
    UUID keyRef = keys.create(account, KeyEnvironment.PRODUCTION);
    UUID bystander = keys.create(account, KeyEnvironment.PRODUCTION);

    withDatabaseDown(
        MAIN,
        "okei",
        () -> {
          assertThatThrownBy(() -> destroy(fixture.destruction(keys), keyRef))
              .isInstanceOf(RuntimeException.class);
          assertThat(fixture.keyPresent(keyRef)).isTrue();
          assertThat(fixture.logTombstone(keyRef)).isEmpty();
          assertThat(fixture.wormObject(KeyEnvironment.PRODUCTION, keyRef)).isPresent();
        });

    assertThat(state(keyRef)).isEqualTo("W--K");
    destroy(fixture.destruction(keys), keyRef);
    assertThat(state(keyRef)).isEqualTo("WML-");
    assertThat(fixture.keyService(CLOCK).subkeys(bystander)).isNotNull();
  }

  @Test
  void keystoreDownLeavesTheAdmittedStateWithTheKey() throws Exception {
    KeyService keys = fixture.keyService(CLOCK);
    UUID account = UUID.randomUUID();
    UUID keyRef = keys.create(account, KeyEnvironment.PRODUCTION);
    UUID bystander = keys.create(account, KeyEnvironment.PRODUCTION);

    withDatabaseDown(
        KEYSTORE,
        KeystorePostgres.DATABASE,
        () -> {
          assertThatThrownBy(() -> destroy(fixture.destruction(keys), keyRef))
              .isInstanceOf(KeystoreAccessException.class)
              .hasNoCause();
          assertThat(fixture.mainTombstone(keyRef)).isPresent();
          assertThat(fixture.wormObject(KeyEnvironment.PRODUCTION, keyRef)).isPresent();
        });

    assertThat(state(keyRef)).isEqualTo("WM-K");
    destroy(fixture.destruction(keys), keyRef);
    assertThat(state(keyRef)).isEqualTo("WML-");
    assertThat(fixture.keyService(CLOCK).subkeys(bystander)).isNotNull();
  }

  @Test
  void keystoreConnectionKilledByTheServerBeforeTheCommitUndoesTheDeleteAndTheLog()
      throws Exception {
    KeyService keys = fixture.keyService(CLOCK);
    UUID account = UUID.randomUUID();
    UUID keyRef = keys.create(account, KeyEnvironment.PRODUCTION);
    UUID bystander = keys.create(account, KeyEnvironment.PRODUCTION);
    KeyDestruction.Probe killer =
        (step, ref) -> {
          if (step == KeyDestruction.Step.KEYSTORE_BEFORE_COMMIT) {
            terminate(KEYSTORE, KeystorePostgres.DATABASE, "ks_app");
          }
        };

    assertThatThrownBy(() -> destroy(destruction(keys, killer), keyRef))
        .isInstanceOf(KeystoreAccessException.class)
        .hasNoCause();

    assertThat(state(keyRef)).isEqualTo("WM-K");
    destroy(fixture.destruction(keys), keyRef);
    assertThat(state(keyRef)).isEqualTo("WML-");
    CLOCK.advance(Duration.ofMillis(1));
    assertThat(fixture.keyService(CLOCK).subkeys(bystander)).isNotNull();
  }

  // Apoio

  @FunctionalInterface
  private interface Body {
    void run() throws Exception;
  }

  /** Recusa conexões novas no banco e derruba as abertas; volta ao normal no fim. */
  private static void withDatabaseDown(PostgreSQLContainer container, String database, Body body)
      throws Exception {
    execute(container, "ALTER DATABASE " + database + " WITH ALLOW_CONNECTIONS false");
    terminate(container, database, null);
    try {
      body.run();
    } finally {
      execute(container, "ALTER DATABASE " + database + " WITH ALLOW_CONNECTIONS true");
    }
  }

  private static void terminate(PostgreSQLContainer container, String database, String role) {
    execute(
        container,
        "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '"
            + database
            + "' AND pid <> pg_backend_pid()"
            + Optional.ofNullable(role).map(r -> " AND usename = '" + r + "'").orElse(""));
  }

  /** Comando do administrador, pelo banco {@code postgres} do mesmo contêiner. */
  private static void execute(PostgreSQLContainer container, String sql) {
    String url =
        "jdbc:postgresql://"
            + container.getHost()
            + ":"
            + container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)
            + "/postgres";
    try (Connection admin =
            DriverManager.getConnection(url, container.getUsername(), container.getPassword());
        Statement statement = admin.createStatement()) {
      statement.execute(sql);
    } catch (SQLException e) {
      throw new IllegalStateException("admin command failed", e);
    }
  }
}
