package io.github.okeimind.privacy;

import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyRepository;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyTombstoneRepository;
import io.github.okeimind.privacy.internal.keys.TombstoneWormKeys;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.adapters.worm.LocalWormAdapter;
import io.github.okeimind.tenancy.TenantContext;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Apoio dos testes da destruição: o banco principal com as migrações reais (papel {@code
 * app_worker}), o keystore (papel {@code ks_app}), a WORM local num diretório e consultas às três
 * fontes de lápide pelo administrador de cada banco, sem passar pelo código que grava.
 */
public final class DestructionFixture {

  private final PostgreSQLContainer mainContainer;
  private final PostgreSQLContainer keystoreContainer;
  private final MigratedPostgres main;
  private final KeystorePostgres keystore;
  private final DataSource worker;
  private final DataSource keystoreApp;
  private final KmsPort kms;
  private final Path wormDirectory;
  private final WormPort worm;

  private DestructionFixture(
      PostgreSQLContainer mainContainer,
      PostgreSQLContainer keystoreContainer,
      MigratedPostgres main,
      KeystorePostgres keystore,
      DataSource worker,
      DataSource keystoreApp,
      KmsPort kms,
      Path wormDirectory) {
    this.mainContainer = mainContainer;
    this.keystoreContainer = keystoreContainer;
    this.main = main;
    this.keystore = keystore;
    this.worker = worker;
    this.keystoreApp = keystoreApp;
    this.kms = kms;
    this.wormDirectory = wormDirectory;
    this.worm = new LocalWormAdapter(wormDirectory);
  }

  /** Migra os dois bancos e prepara a WORM e o KMS, com chave mestra nova no diretório dado. */
  public static DestructionFixture start(
      PostgreSQLContainer mainContainer, PostgreSQLContainer keystoreContainer, Path directory)
      throws SQLException {
    return start(
        mainContainer,
        KeystorePostgres.migrate(keystoreContainer),
        TestMasterKeys.write(directory.resolve("kms")).kms(),
        directory.resolve("worm"));
  }

  /** Migra o principal e usa o keystore e o KMS já preparados por quem chama. */
  public static DestructionFixture start(
      PostgreSQLContainer mainContainer, KeystorePostgres keystore, KmsPort kms, Path wormDirectory)
      throws SQLException {
    return start(MigratedPostgres.migrate(mainContainer), keystore, kms, wormDirectory);
  }

  /** Usa o principal e o keystore já migrados por quem chama, com as senhas de papel dele. */
  public static DestructionFixture start(
      MigratedPostgres main, KeystorePostgres keystore, KmsPort kms, Path wormDirectory)
      throws SQLException {
    PostgreSQLContainer mainContainer = main.container();
    PGSimpleDataSource worker = new PGSimpleDataSource();
    worker.setUrl(mainContainer.getJdbcUrl());
    worker.setUser("app_worker");
    worker.setPassword(main.passwordOf("app_worker"));
    PGSimpleDataSource app = new PGSimpleDataSource();
    app.setUrl(keystore.jdbcUrl());
    app.setUser("ks_app");
    app.setPassword(keystore.passwordOf("ks_app"));
    return new DestructionFixture(
        mainContainer, keystore.container(), main, keystore, worker, app, kms, wormDirectory);
  }

  public MigratedPostgres main() {
    return main;
  }

  public KeystorePostgres keystore() {
    return keystore;
  }

  public PostgreSQLContainer mainContainer() {
    return mainContainer;
  }

  public PostgreSQLContainer keystoreContainer() {
    return keystoreContainer;
  }

  /** {@code DataSource} do principal com o papel {@code app_worker}. */
  public DataSource worker() {
    return worker;
  }

  /** {@code DataSource} do keystore com o papel {@code ks_app}. */
  public DataSource keystoreApp() {
    return keystoreApp;
  }

  public KmsPort kms() {
    return kms;
  }

  public WormPort worm() {
    return worm;
  }

  public Path wormDirectory() {
    return wormDirectory;
  }

  public KeyService keyService(Clock clock) {
    return new KeyService(new JdbcSignerKeyRepository(keystoreApp), kms, clock);
  }

  public KeyDestruction destruction(KeyService keys) {
    return destruction(
        keys,
        worm,
        DestructionScopeResolver.NONE,
        KeyDestructionHook.NONE,
        KeyDestruction.Probe.NONE);
  }

  public KeyDestruction destruction(
      KeyService keys,
      WormPort wormPort,
      DestructionScopeResolver resolver,
      KeyDestructionHook hook,
      KeyDestruction.Probe probe) {
    return new KeyDestruction(
        keys,
        new JdbcSignerKeyRepository(keystoreApp),
        new JdbcSignerKeyTombstoneRepository(worker),
        wormPort,
        worker,
        resolver,
        hook,
        probe);
  }

  /**
   * Destruição sobre o {@code DataSource} e o {@link TenantContext} dados, que precisam ser os
   * mesmos, como na aplicação. Com {@code failAfter}, a destruição cai logo depois do passo com
   * esse nome ({@code WORM_WRITTEN}, {@code MAIN_COMMITTED}, {@code KEYSTORE_BEFORE_COMMIT} ou
   * {@code KEYSTORE_COMMITTED}).
   */
  public KeyDestruction destruction(
      KeyService keys,
      DataSource main,
      TenantContext tenants,
      DestructionScopeResolver resolver,
      KeyDestructionHook hook,
      @Nullable String failAfter) {
    KeyDestruction.Probe probe =
        failAfter == null
            ? KeyDestruction.Probe.NONE
            : (step, keyRef) -> {
              if (step.name().equals(failAfter)) {
                throw new IllegalStateException("crash after " + step);
              }
            };
    return new KeyDestruction(
        keys,
        new JdbcSignerKeyRepository(keystoreApp),
        new JdbcSignerKeyTombstoneRepository(main),
        worm,
        main,
        resolver,
        hook,
        probe,
        tenants);
  }

  /** Verificador de destruição sobre o principal dado, com as cobranças extras. */
  public DestructionVerifier verifier(DataSource main, List<DestructionVerifier.Check> checks) {
    return new DestructionVerifier(
        new JdbcSignerKeyRepository(keystoreApp),
        new JdbcSignerKeyTombstoneRepository(main),
        worm,
        new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
        Clock.fixed(java.time.Instant.parse("2026-12-12T23:00:00Z"), java.time.ZoneOffset.UTC),
        checks);
  }

  // Consultas às três fontes, pelo administrador de cada banco

  /** Bytes da versão mais antiga do objeto de lápide da WORM. */
  public Optional<byte[]> wormObject(KeyEnvironment environment, UUID keyRef) {
    String key = TombstoneWormKeys.of(environment, keyRef);
    List<String> versions = worm.versions(key);
    return versions.isEmpty() ? Optional.empty() : worm.read(key, versions.getFirst());
  }

  /** Lápide do principal como texto {@code destroyed_at reason}, lida pelo administrador. */
  public Optional<String> mainTombstone(UUID keyRef) throws SQLException {
    try (Connection admin = main.admin()) {
      return tombstone(admin, "public.signer_key_tombstone", keyRef);
    }
  }

  /** Lápide do {@code tombstone_log} como texto {@code destroyed_at reason}. */
  public Optional<String> logTombstone(UUID keyRef) throws SQLException {
    try (Connection admin = keystore.admin()) {
      return tombstone(admin, "tombstone_log", keyRef);
    }
  }

  public boolean keyPresent(UUID keyRef) throws SQLException {
    try (Connection admin = keystore.admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT 1 FROM signer_key WHERE key_ref = ?")) {
      statement.setObject(1, keyRef);
      try (ResultSet result = statement.executeQuery()) {
        return result.next();
      }
    }
  }

  public long count(Connection connection, String table) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet result = statement.executeQuery("SELECT count(*) FROM " + table)) {
      result.next();
      return result.getLong(1);
    }
  }

  /** Conexão com o administrador num banco do contêiner do principal. */
  public Connection mainAdmin() throws SQLException {
    return DriverManager.getConnection(
        mainContainer.getJdbcUrl(), mainContainer.getUsername(), mainContainer.getPassword());
  }

  private static Optional<String> tombstone(Connection connection, String table, UUID keyRef)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT to_char(destroyed_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"'),"
                + " reason FROM "
                + table
                + " WHERE key_ref = ?")) {
      statement.setObject(1, keyRef);
      try (ResultSet result = statement.executeQuery()) {
        return result.next()
            ? Optional.of(result.getString(1) + " " + result.getString(2))
            : Optional.empty();
      }
    }
  }
}
