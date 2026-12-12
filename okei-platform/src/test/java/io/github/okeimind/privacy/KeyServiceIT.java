package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.OkeiApplication;
import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.privacy.internal.keys.Aead;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyRepository;
import io.github.okeimind.privacy.internal.keys.KeyWrapping;
import io.github.okeimind.shared.MutableClock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * {@link KeyService} contra o keystore real, com o papel {@code ks_app}. Cada ataque é feito pelo
 * próprio {@code ks_app} com SQL direto sobre a linha (o papel não tem {@code UPDATE}, então a
 * troca é {@code DELETE} e {@code INSERT}), lido por uma instância nova do serviço, sem cache, e
 * tem o controle que abre: a mesma reinserção com os valores originais.
 */
@Testcontainers
class KeyServiceIT {

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  private static KeystorePostgres keystore;
  private static DataSource runtime;

  @TempDir static Path masterKeys;

  @BeforeAll
  static void migrate() throws SQLException {
    keystore = KeystorePostgres.migrate(KEYSTORE);
    PGSimpleDataSource dataSource = new PGSimpleDataSource();
    dataSource.setUrl(keystore.jdbcUrl());
    dataSource.setUser("ks_app");
    dataSource.setPassword(keystore.passwordOf("ks_app"));
    runtime = dataSource;
  }

  private static final MutableClock CLOCK =
      new MutableClock(Instant.parse("2026-12-12T10:00:00.123456Z"), ZoneOffset.UTC);

  private static KmsPort kms;

  private static final java.util.concurrent.atomic.AtomicInteger OTHER_KEK_VERSIONS =
      new java.util.concurrent.atomic.AtomicInteger(1000);

  private static synchronized KmsPort kms() {
    if (kms == null) {
      kms = TestMasterKeys.write(masterKeys.resolve("main")).kms();
    }
    return kms;
  }

  private static KeyService service() {
    return new KeyService(new JdbcSignerKeyRepository(runtime), kms(), CLOCK);
  }

  // Ciclo

  @Test
  void createdKeyUnwrapsInAnotherInstanceAndTheColumnHoldsOnlyTheWrappedForm() throws Exception {
    UUID account = UUID.randomUUID();
    UUID keyRef = service().create(account, KeyEnvironment.PRODUCTION);

    SignerSubkeys first = service().subkeys(keyRef);
    SignerSubkeys second = service().subkeys(keyRef);

    assertThat(keyRef.version()).isEqualTo(4);
    assertThat(keyRef.variant()).isEqualTo(2);
    assertThat(second.trailHmac()).isEqualTo(first.trailHmac());
    assertThat(second.fieldEncryption()).isEqualTo(first.fieldEncryption());
    Row row = read(keyRef);
    assertThat(row.accountId()).isEqualTo(account);
    assertThat(row.environment()).isEqualTo("production");
    assertThat(row.wrapped()).hasSize(60);
    assertThat(row.kekVersion()).isEqualTo(1);

    byte[] signerKey = openByHand(row);
    assertThat(SignerSubkeys.derive(signerKey).trailHmac()).isEqualTo(first.trailHmac());
    assertThat(HexFormat.of().formatHex(row.wrapped()))
        .doesNotContain(HexFormat.of().formatHex(signerKey));
  }

  @Test
  void keyRefsAreRandomAndTheTwoEnvironmentsUnwrap() {
    UUID account = UUID.randomUUID();
    List<UUID> refs = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      refs.add(
          service()
              .create(account, i % 2 == 0 ? KeyEnvironment.PRODUCTION : KeyEnvironment.SANDBOX));
    }

    assertThat(refs)
        .doesNotHaveDuplicates()
        .allSatisfy(ref -> assertThat(ref.version()).isEqualTo(4));
    KeyService reader = service();
    assertThat(refs).allSatisfy(ref -> assertThat(reader.subkeys(ref)).isNotNull());
  }

  @Test
  void missingKeyIsATypedException() {
    assertThatThrownBy(() -> service().subkeys(UUID.randomUUID()))
        .isInstanceOf(SignerKeyNotFoundException.class)
        .hasMessage("signer key not found in the keystore");
  }

  // Ataques pelo ks_app, com SQL direto sobre a linha

  @Test
  void wrappedKeyCopiedToAnotherKeyRefOfTheSameAccountDoesNotOpen() throws Exception {
    Row original = read(service().create(UUID.randomUUID(), KeyEnvironment.PRODUCTION));
    Row copy = original.withKeyRef(UUID.randomUUID());
    insert(copy);

    assertRefused(copy, original);
    assertOpensAfterReinsertion(original);
  }

  @Test
  void wrappedKeyCopiedToAnotherAccountDoesNotOpen() throws Exception {
    Row original = read(service().create(UUID.randomUUID(), KeyEnvironment.PRODUCTION));
    Row copy = original.withKeyRef(UUID.randomUUID()).withAccount(UUID.randomUUID());
    insert(copy);

    assertRefused(copy, original);
    assertOpensAfterReinsertion(original);
  }

  @Test
  void accountChangedOnTheRowItselfDoesNotOpen() throws Exception {
    Row original = read(service().create(UUID.randomUUID(), KeyEnvironment.SANDBOX));
    Row tampered = original.withAccount(UUID.randomUUID());
    replace(original, tampered);

    assertRefused(tampered, original);
    replace(tampered, original);
    assertThat(service().subkeys(original.keyRef())).isNotNull();
  }

  @Test
  void keyRefAndAccountSwappedDoNotOpen() throws Exception {
    Row original = read(service().create(UUID.randomUUID(), KeyEnvironment.PRODUCTION));
    Row swapped = original.withKeyRef(original.accountId()).withAccount(original.keyRef());
    insert(swapped);

    assertRefused(swapped, original);
    assertOpensAfterReinsertion(original);
  }

  @Test
  void environmentChangedFromProductionToSandboxOnTheRowDoesNotOpen() throws Exception {
    Row original = read(service().create(UUID.randomUUID(), KeyEnvironment.PRODUCTION));
    Row tampered = original.withEnvironment("sandbox");
    replace(original, tampered);

    assertRefused(tampered, original);
    replace(tampered, original);
    assertThat(service().subkeys(original.keyRef())).isNotNull();
  }

  @Test
  void environmentChangedFromSandboxToProductionOnTheRowDoesNotOpen() throws Exception {
    Row original = read(service().create(UUID.randomUUID(), KeyEnvironment.SANDBOX));
    Row tampered = original.withEnvironment("production");
    replace(original, tampered);

    assertRefused(tampered, original);
    replace(tampered, original);
    assertThat(service().subkeys(original.keyRef())).isNotNull();
  }

  @Test
  void wrappedKeysSwappedBetweenTwoSignersOfTheSameAccountDoNotOpen() throws Exception {
    UUID account = UUID.randomUUID();
    Row first = read(service().create(account, KeyEnvironment.PRODUCTION));
    Row second = read(service().create(account, KeyEnvironment.PRODUCTION));
    Row firstWithSecond = first.withWrapped(second.wrapped());
    Row secondWithFirst = second.withWrapped(first.wrapped());
    replace(first, firstWithSecond);
    replace(second, secondWithFirst);

    assertRefused(firstWithSecond, first);
    assertRefused(secondWithFirst, second);
    replace(firstWithSecond, first);
    replace(secondWithFirst, second);
    assertThat(service().subkeys(first.keyRef())).isNotNull();
    assertThat(service().subkeys(second.keyRef())).isNotNull();
  }

  @Test
  void keyWrappedByAnotherKekDoesNotOpen() throws Exception {
    Row original = read(service().create(UUID.randomUUID(), KeyEnvironment.PRODUCTION));
    int otherVersion = OTHER_KEK_VERSIONS.incrementAndGet();
    try (Connection app = runtime.getConnection();
        PreparedStatement statement =
            app.prepareStatement(
                "INSERT INTO kek (version, wrapped_data_key, created_at) VALUES (?, ?, ?)")) {
      statement.setInt(1, otherVersion);
      statement.setBytes(
          2, kms().generateDataKey(KeyWrapping.dataKeyContext(otherVersion)).wrapped());
      statement.setTimestamp(3, Timestamp.from(CLOCK.instant()));
      statement.executeUpdate();
    }
    Row tampered = original.withKekVersion(otherVersion);
    replace(original, tampered);

    assertThatThrownBy(() -> service().subkeys(tampered.keyRef()))
        .isInstanceOfSatisfying(
            KeyUnwrapException.class,
            e -> assertThat(e.stage()).isEqualTo(KeyUnwrapException.Stage.SIGNER_KEY));
    replace(tampered, original);
    assertThat(service().subkeys(original.keyRef())).isNotNull();
  }

  @Test
  void dataKeyDoesNotOpenInAnotherKmsWithAnotherMasterKey() throws Exception {
    UUID keyRef = service().create(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    KmsPort otherKms = TestMasterKeys.write(masterKeys.resolve("other-" + keyRef)).kms();
    KeyService withOtherKms = new KeyService(new JdbcSignerKeyRepository(runtime), otherKms, CLOCK);

    assertThatThrownBy(() -> withOtherKms.subkeys(keyRef))
        .isInstanceOfSatisfying(
            KeyUnwrapException.class,
            e -> assertThat(e.stage()).isEqualTo(KeyUnwrapException.Stage.DATA_KEY))
        .hasMessage("data key does not unwrap with this KMS");
    assertThat(service().subkeys(keyRef)).isNotNull();
  }

  // Falha do JDBC sem a linha na mensagem nem na causa

  @Test
  void constraintViolationInTheRepositoryKeepsTheWrappedKeyOutOfTheStackTrace() throws Exception {
    JdbcSignerKeyRepository repository = new JdbcSignerKeyRepository(runtime);
    Row existing = read(service().create(UUID.randomUUID(), KeyEnvironment.PRODUCTION));
    byte[] shortWrapped = TestMasterKeys.randomBytes(59);
    byte[] validWrapped = TestMasterKeys.randomBytes(60);

    List<Object[]> cases =
        List.of(
            new Object[] {"23514", UUID.randomUUID(), shortWrapped},
            new Object[] {"23505", existing.keyRef(), validWrapped});
    for (Object[] attempt : cases) {
      byte[] wrapped = (byte[]) attempt[2];
      Throwable error =
          org.assertj.core.api.Assertions.catchThrowable(() ->
              repository.insertSignerKey(
                  new io.github.okeimind.privacy.internal.keys.SignerKeyRepository.StoredSignerKey(
                      (UUID) attempt[1],
                      existing.accountId(),
                      KeyEnvironment.PRODUCTION,
                      wrapped,
                      1),
                  CLOCK.instant()));
      assertThat(error)
          .isInstanceOfSatisfying(
              KeystoreAccessException.class, e -> assertThat(e.sqlState()).isEqualTo(attempt[0]))
          .hasNoCause()
          .hasMessage("keystore write failed with SQLSTATE " + attempt[0]);
      java.io.StringWriter trace = new java.io.StringWriter();
      error.printStackTrace(new java.io.PrintWriter(trace));
      assertThat(trace.toString())
          .doesNotContain(forms(wrapped))
          .doesNotContain(forms(existing.wrapped()))
          .doesNotContain("Failing row");
    }
  }

  // Cache

  @Test
  void cachedKeyIsServedForSixtySecondsWithoutTheKeystoreNorTheKmsAndThenReadAgain()
      throws Exception {
    MutableClock clock =
        new MutableClock(Instant.parse("2026-12-12T11:00:00.500Z"), ZoneOffset.UTC);
    InMemoryKms countingKms = new InMemoryKms();
    // Banco próprio: a KEK de dados deste teste é do InMemoryKms dele
    DataSource own = newKeystoreDatabase("okei_keystore_cache");
    KeyService keys = new KeyService(new JdbcSignerKeyRepository(own), countingKms, clock);
    UUID keyRef = keys.create(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    UUID other = keys.create(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    UUID neverRead = keys.create(UUID.randomUUID(), KeyEnvironment.SANDBOX);
    KeyService reader = new KeyService(new JdbcSignerKeyRepository(own), countingKms, clock);

    byte[] hmac = reader.subkeys(keyRef).trailHmac();
    long unwrapsAfterTheFirstRead = countingKms.unwraps();
    deleteRow(own, keyRef);

    clock.advance(Duration.ofSeconds(60).minusMillis(1));
    assertThat(reader.subkeys(keyRef).trailHmac()).isEqualTo(hmac);
    assertThat(reader.subkeys(other)).isNotNull();
    assertThat(countingKms.unwraps()).as("KEK em cache").isEqualTo(unwrapsAfterTheFirstRead);

    clock.advance(Duration.ofMillis(1));
    assertThatThrownBy(() -> reader.subkeys(keyRef)).isInstanceOf(SignerKeyNotFoundException.class);
    assertThat(reader.subkeys(neverRead)).isNotNull();
    assertThat(countingKms.unwraps())
        .as("KEK vencida volta ao KMS")
        .isEqualTo(unwrapsAfterTheFirstRead + 1);
  }

  @Test
  void evictTakesTheKeyOutOfTheCacheAtOnce() throws Exception {
    KeyService keys = service();
    UUID keyRef = keys.create(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    assertThat(keys.subkeys(keyRef)).isNotNull();
    deleteRow(runtime, keyRef);
    assertThat(keys.subkeys(keyRef)).as("ainda em cache").isNotNull();

    keys.evict(keyRef);

    assertThatThrownBy(() -> keys.subkeys(keyRef)).isInstanceOf(SignerKeyNotFoundException.class);
  }

  // Contexto da aplicação

  @Test
  void applicationInTheApiProfileMigratesTheKeystoreAndRunsTheCycleAsKsApp(@TempDir Path dir)
      throws Exception {
    String database = "okei_keystore_app";
    keystore.executeAsAdmin("CREATE DATABASE " + database);
    String url = jdbcUrl(database);
    TestMasterKeys.MasterKey master = TestMasterKeys.write(dir);

    try (ConfigurableApplicationContext context =
        new SpringApplicationBuilder(OkeiApplication.class)
            .profiles("api", "test")
            .web(WebApplicationType.NONE)
            .run(
                "--okei.environment=test",
                "--okei.keystore.datasource.url=" + url,
                "--okei.keystore.datasource.username=ks_app",
                "--okei.keystore.datasource.password=" + keystore.passwordOf("ks_app"),
                "--okei.keystore.flyway.enabled=true",
                "--okei.keystore.flyway.user=" + KEYSTORE.getUsername(),
                "--okei.keystore.flyway.password=" + KEYSTORE.getPassword(),
                "--okei.kms.local.master-key-file=" + master.file())) {
      KeyService keys = context.getBean(KeyService.class);
      UUID keyRef = keys.create(UUID.randomUUID(), KeyEnvironment.SANDBOX);
      assertThat(keys.subkeys(keyRef)).isNotNull();
    }
    try (Connection admin =
            java.sql.DriverManager.getConnection(
                url, KEYSTORE.getUsername(), KEYSTORE.getPassword());
        ResultSet result =
            admin
                .createStatement()
                .executeQuery("SELECT count(*), max(environment) FROM signer_key")) {
      assertThat(result.next()).isTrue();
      assertThat(result.getInt(1)).isEqualTo(1);
      assertThat(result.getString(2)).isEqualTo("sandbox");
    }
  }

  // Latência, registrada sem critério

  @Test
  void unwrapLatencyIsRecorded() throws Exception {
    KeyService writer = service();
    UUID account = UUID.randomUUID();
    List<UUID> refs = new ArrayList<>();
    for (int i = 0; i < 200; i++) {
      refs.add(writer.create(account, KeyEnvironment.PRODUCTION));
    }
    KeyService warm = service();
    warm.subkeys(refs.getFirst());
    long[] cold = new long[refs.size() - 1];
    for (int i = 1; i < refs.size(); i++) {
      long start = System.nanoTime();
      warm.subkeys(refs.get(i));
      cold[i - 1] = System.nanoTime() - start;
    }
    long[] cached = new long[refs.size()];
    for (int i = 0; i < refs.size(); i++) {
      long start = System.nanoTime();
      warm.subkeys(refs.get(i));
      cached[i] = System.nanoTime() - start;
    }
    String report =
        "unwrap com a KEK em cache e a chave fria (mediana / p95, µs): "
            + percentiles(cold)
            + "\nunwrap com a chave em cache (mediana / p95, µs): "
            + percentiles(cached)
            + "\n";
    Path out = Path.of("target", "keystore-unwrap-latency.txt");
    Files.createDirectories(out.getParent());
    Files.writeString(out, report);
    assertThat(report).isNotBlank();
  }

  // Apoio

  record Row(UUID keyRef, UUID accountId, String environment, byte[] wrapped, int kekVersion) {
    Row withKeyRef(UUID value) {
      return new Row(value, accountId, environment, wrapped, kekVersion);
    }

    Row withAccount(UUID value) {
      return new Row(keyRef, value, environment, wrapped, kekVersion);
    }

    Row withEnvironment(String value) {
      return new Row(keyRef, accountId, value, wrapped, kekVersion);
    }

    Row withWrapped(byte[] value) {
      return new Row(keyRef, accountId, environment, value, kekVersion);
    }

    Row withKekVersion(int value) {
      return new Row(keyRef, accountId, environment, wrapped, value);
    }
  }

  private static Row read(UUID keyRef) throws SQLException {
    try (Connection app = runtime.getConnection();
        PreparedStatement statement =
            app.prepareStatement(
                "SELECT key_ref, account_id, environment, wrapped_key, kek_version"
                    + " FROM signer_key WHERE key_ref = ?")) {
      statement.setObject(1, keyRef);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return new Row(
            result.getObject(1, UUID.class),
            result.getObject(2, UUID.class),
            result.getString(3),
            result.getBytes(4),
            result.getInt(5));
      }
    }
  }

  private static void insert(Row row) throws SQLException {
    try (Connection app = runtime.getConnection()) {
      insert(app, row);
    }
  }

  private static void insert(Connection app, Row row) throws SQLException {
    try (PreparedStatement statement =
        app.prepareStatement(
            "INSERT INTO signer_key"
                + " (key_ref, account_id, environment, wrapped_key, kek_version, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?)")) {
      statement.setObject(1, row.keyRef());
      statement.setObject(2, row.accountId());
      statement.setString(3, row.environment());
      statement.setBytes(4, row.wrapped());
      statement.setInt(5, row.kekVersion());
      statement.setTimestamp(6, Timestamp.from(CLOCK.instant()));
      statement.executeUpdate();
    }
  }

  /** Troca a linha pelo ks_app: DELETE e INSERT na mesma transação. */
  private static void replace(Row current, Row next) throws SQLException {
    try (Connection app = runtime.getConnection()) {
      app.setAutoCommit(false);
      deleteRow(app, current.keyRef());
      insert(app, next);
      app.commit();
    }
  }

  private static void deleteRow(DataSource dataSource, UUID keyRef) throws SQLException {
    try (Connection app = dataSource.getConnection()) {
      deleteRow(app, keyRef);
    }
  }

  private static void deleteRow(Connection app, UUID keyRef) throws SQLException {
    try (PreparedStatement statement =
        app.prepareStatement("DELETE FROM signer_key WHERE key_ref = ?")) {
      statement.setObject(1, keyRef);
      assertThat(statement.executeUpdate()).isEqualTo(1);
    }
  }

  /** A troca não abre, com exceção tipada e sem byte de chave, de wrapped_key nem de AAD. */
  private static void assertRefused(Row tampered, Row original) throws SQLException {
    byte[] signerKey = openByHand(original);
    byte[] aad =
        KeyWrapping.signerKeyAad(
            original.keyRef(),
            original.accountId(),
            KeyEnvironment.fromValue(original.environment()));
    assertThatThrownBy(() -> service().subkeys(tampered.keyRef()))
        .isInstanceOfSatisfying(
            KeyUnwrapException.class,
            e -> assertThat(e.stage()).isEqualTo(KeyUnwrapException.Stage.SIGNER_KEY))
        .hasMessage("signer key does not unwrap with its key_ref, account and environment")
        .hasNoCause()
        .satisfies(error ->
            assertThat(String.valueOf(error))
                .doesNotContain(forms(signerKey))
                .doesNotContain(forms(original.wrapped()))
                .doesNotContain(forms(aad)));
  }

  private static void assertOpensAfterReinsertion(Row original) throws SQLException {
    replace(original, original);
    assertThat(service().subkeys(original.keyRef())).isNotNull();
  }

  /** Abre a linha sem o serviço, com a KEK do KMS e a AAD da própria linha. */
  private static byte[] openByHand(Row row) throws SQLException {
    byte[] wrappedKek;
    try (Connection app = runtime.getConnection();
        PreparedStatement statement =
            app.prepareStatement("SELECT wrapped_data_key FROM kek WHERE version = ?")) {
      statement.setInt(1, row.kekVersion());
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        wrappedKek = result.getBytes(1);
      }
    }
    byte[] kek = kms().unwrapDataKey(wrappedKek, KeyWrapping.dataKeyContext(row.kekVersion()));
    return Aead.decrypt(
        Aead.key(kek),
        row.wrapped(),
        KeyWrapping.signerKeyAad(
            row.keyRef(), row.accountId(), KeyEnvironment.fromValue(row.environment())));
  }

  private static String[] forms(byte[] bytes) {
    return new String[] {
      HexFormat.of().formatHex(bytes),
      HexFormat.of().withUpperCase().formatHex(bytes),
      Base64.getEncoder().encodeToString(bytes),
      Arrays.toString(bytes)
    };
  }

  private static DataSource newKeystoreDatabase(String database) throws SQLException {
    keystore.executeAsAdmin("CREATE DATABASE " + database);
    KeystorePostgresMigrations.migrate(
        jdbcUrl(database), KEYSTORE.getUsername(), KEYSTORE.getPassword());
    PGSimpleDataSource dataSource = new PGSimpleDataSource();
    dataSource.setUrl(jdbcUrl(database));
    dataSource.setUser("ks_app");
    dataSource.setPassword(keystore.passwordOf("ks_app"));
    return dataSource;
  }

  private static String jdbcUrl(String database) {
    return "jdbc:postgresql://"
        + KEYSTORE.getHost()
        + ":"
        + KEYSTORE.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)
        + "/"
        + database;
  }

  private static String percentiles(long[] nanos) {
    long[] sorted = nanos.clone();
    Arrays.sort(sorted);
    double median = sorted[sorted.length / 2] / 1000.0;
    double p95 = sorted[(int) Math.ceil(sorted.length * 0.95) - 1] / 1000.0;
    return String.format(java.util.Locale.ROOT, "%.1f / %.1f", median, p95);
  }

  /** Migrações do keystore num banco novo do mesmo cluster, com o administrador. */
  private static final class KeystorePostgresMigrations {
    static void migrate(String url, String user, String password) {
      org.flywaydb.core.Flyway.configure()
          .dataSource(url, user, password)
          .locations("classpath:db/keystore")
          .load()
          .migrate();
    }
  }
}
