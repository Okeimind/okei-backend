package io.github.okeimind.privacy.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.db.KeystorePostgres;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.privacy.DestructionActor;
import io.github.okeimind.privacy.DestructionFixture;
import io.github.okeimind.privacy.DestructionReason;
import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.KeyService;
import io.github.okeimind.privacy.internal.keys.JdbcSignerKeyRepository;
import io.github.okeimind.shared.MutableClock;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * HMAC da trilha e cifra de campo e de imagem fim a fim, com o keystore real pelo {@code ks_app} e
 * o banco principal pelo {@code app_worker}. Os ataques fazem o que o atacante com escrita nos
 * bancos consegue: copiar a linha da {@code signer_key} para outro dono, conta ou ambiente, e mover
 * o texto cifrado por SQL para outra coluna ou outra linha. Cada leitura atacada passa por uma
 * instância nova do {@code KeyService}, sem cache, e cada ataque tem o controle que abre.
 *
 * <p>O texto cifrado fica numa tabela só dos testes, {@code crypto_probe}, com duas colunas
 * cifradas e o tenant da linha; o vínculo usa o nome físico dela.
 */
@Testcontainers
class CryptoKeystoreIT {

  @Container private static final PostgreSQLContainer KEYSTORE = KeystorePostgres.newContainer();

  @Container private static final PostgreSQLContainer MAIN = MigratedPostgres.newContainer();

  @TempDir static Path directory;

  private static DestructionFixture fixture;

  private static final MutableClock CLOCK =
      new MutableClock(Instant.parse("2026-12-12T10:00:00.123456Z"), ZoneOffset.UTC);

  private static final String TABLE = "crypto_probe";

  @BeforeAll
  static void start() throws SQLException {
    fixture = DestructionFixture.start(MAIN, KEYSTORE, directory);
    try (Connection admin = fixture.main().admin();
        Statement statement = admin.createStatement()) {
      statement.execute(
          "CREATE TABLE public.crypto_probe (id uuid PRIMARY KEY, organization_id uuid NOT NULL,"
              + " account_id uuid NOT NULL, environment text NOT NULL, key_ref uuid NOT NULL,"
              + " phone_enc bytea, email_enc bytea)");
      statement.execute("GRANT SELECT, INSERT, UPDATE ON public.crypto_probe TO app_worker");
    }
  }

  private static KeyService keys() {
    return fixture.keyService(CLOCK);
  }

  private static SubkeyLease lease(KeyService keys) {
    return new SubkeyLease(keys, SubkeyLease.Observer.NONE);
  }

  private static FieldCrypto field() {
    return new FieldCrypto(lease(keys()), FieldCrypto.DEFAULT_MAX_BYTES);
  }

  private static TrailHmac hmac() {
    return new TrailHmac(lease(keys()), TrailHmac.CONSTANT_TIME);
  }

  private static ImageCrypto image() {
    return new ImageCrypto(lease(keys()), ImageCrypto.DEFAULT_MAX_BYTES);
  }

  /** Linha da tabela de teste: tenant, dono e id. */
  private record Probe(
      UUID id, UUID organizationId, UUID accountId, KeyEnvironment environment, UUID keyRef) {

    FieldBinding binding(String column) {
      return new FieldBinding(environment, organizationId, accountId, keyRef, TABLE, column, id);
    }
  }

  /** Signatário novo com uma linha cifrada: telefone e e-mail, gravados pelo app_worker. */
  private static Probe signerRow(UUID organization, UUID account, KeyEnvironment environment)
      throws SQLException {
    UUID keyRef = keys().create(account, environment);
    Probe probe = new Probe(UUID.randomUUID(), organization, account, environment, keyRef);
    FieldCrypto field = field();
    byte[] phone = field.encrypt(probe.binding("phone_enc"), phoneOf(probe));
    byte[] email = field.encrypt(probe.binding("email_enc"), emailOf(probe));
    try (Connection worker = fixture.worker().getConnection();
        PreparedStatement statement =
            worker.prepareStatement(
                "INSERT INTO public.crypto_probe VALUES (?, ?, ?, ?, ?, ?, ?)")) {
      statement.setObject(1, probe.id());
      statement.setObject(2, organization);
      statement.setObject(3, account);
      statement.setString(4, environment.value());
      statement.setObject(5, keyRef);
      statement.setBytes(6, phone);
      statement.setBytes(7, email);
      statement.executeUpdate();
    }
    return probe;
  }

  private static String phoneOf(Probe probe) {
    return String.format(
        Locale.ROOT, "+55009%08d", Math.floorMod(probe.id().hashCode(), 100_000_000));
  }

  private static String emailOf(Probe probe) {
    return "signer-" + probe.id().toString().substring(0, 8) + "@example.com";
  }

  /** Bytes guardados numa coluna da linha, lidos pelo app_worker. */
  private static byte[] stored(UUID id, String column) throws SQLException {
    try (Connection worker = fixture.worker().getConnection();
        PreparedStatement statement =
            worker.prepareStatement(
                "SELECT " + column + " FROM public.crypto_probe WHERE id = ?")) {
      statement.setObject(1, id);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return result.getBytes(1);
      }
    }
  }

  /** O atacante, com o papel de runtime, grava SQL direto na tabela. */
  private static void attackerUpdates(String sql, Object... parameters) throws SQLException {
    try (Connection worker = fixture.worker().getConnection();
        PreparedStatement statement = worker.prepareStatement(sql)) {
      for (int i = 0; i < parameters.length; i++) {
        statement.setObject(i + 1, parameters[i]);
      }
      assertThat(statement.executeUpdate()).isEqualTo(1);
    }
  }

  // Chave de outro signatário

  @ParameterizedTest(name = "chave de B: {0}")
  @ValueSource(strings = {"same account", "other account", "other environment"})
  void ciphertextOfSignerADoesNotOpenWithTheKeyOfSignerB(String where) throws Exception {
    UUID organization = UUID.randomUUID();
    UUID account = UUID.randomUUID();
    Probe a = signerRow(organization, account, KeyEnvironment.PRODUCTION);
    UUID b =
        switch (where) {
          case "same account" -> keys().create(account, KeyEnvironment.PRODUCTION);
          case "other account" -> keys().create(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
          default -> keys().create(account, KeyEnvironment.SANDBOX);
        };
    byte[] sealed = stored(a.id(), "phone_enc");
    FieldBinding withB =
        new FieldBinding(a.environment(), organization, account, b, TABLE, "phone_enc", a.id());

    assertAuthenticationFailure(() -> field().decrypt(withB, sealed));
    assertThat(hmac().hmac(b, phoneOf(a))).isNotEqualTo(hmac().hmac(a.keyRef(), phoneOf(a)));
    assertThat(field().decrypt(a.binding("phone_enc"), sealed)).isEqualTo(phoneOf(a));
  }

  // Linha da signer_key copiada

  @Test
  void keystoreRowCopiedToAnotherKeyRefDoesNotUnwrapForAnyOperation() throws Exception {
    Probe a = signerRow(UUID.randomUUID(), UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    KeyRow original = KeyRow.read(a.keyRef());
    UUID copy = UUID.randomUUID();
    original.withKeyRef(copy).insertAsKsApp();

    assertUnwrapRefusedEverywhere(copy, a);
    assertThat(field().decrypt(a.binding("phone_enc"), stored(a.id(), "phone_enc")))
        .isEqualTo(phoneOf(a));
  }

  @Test
  void keystoreRowCopiedToAnotherAccountDoesNotUnwrapForAnyOperation() throws Exception {
    Probe a = signerRow(UUID.randomUUID(), UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    KeyRow original = KeyRow.read(a.keyRef());
    UUID copy = UUID.randomUUID();
    original.withKeyRef(copy).withAccount(UUID.randomUUID()).insertAsKsApp();

    assertUnwrapRefusedEverywhere(copy, a);
    assertThat(field().decrypt(a.binding("phone_enc"), stored(a.id(), "phone_enc")))
        .isEqualTo(phoneOf(a));
  }

  @ParameterizedTest(name = "{0} para o outro ambiente")
  @ValueSource(strings = {"production", "sandbox"})
  void keystoreRowMovedToTheOtherEnvironmentDoesNotUnwrapForAnyOperation(String from)
      throws Exception {
    KeyEnvironment environment = KeyEnvironment.fromValue(from);
    Probe a = signerRow(UUID.randomUUID(), UUID.randomUUID(), environment);
    KeyRow original = KeyRow.read(a.keyRef());
    KeyRow moved =
        original.withEnvironment(
            environment == KeyEnvironment.PRODUCTION ? "sandbox" : "production");
    original.replaceWith(moved);

    assertUnwrapRefusedEverywhere(a.keyRef(), a);
    moved.replaceWith(original);
    assertThat(field().decrypt(a.binding("phone_enc"), stored(a.id(), "phone_enc")))
        .isEqualTo(phoneOf(a));
  }

  private static void assertUnwrapRefusedEverywhere(UUID keyRef, Probe a) throws SQLException {
    FieldBinding binding =
        new FieldBinding(
            a.environment(), a.organizationId(), a.accountId(), keyRef, TABLE, "phone_enc", a.id());
    ImageBinding imageBinding =
        new ImageBinding(
            a.environment(), a.organizationId(), a.accountId(), keyRef, UUID.randomUUID());
    byte[] sealed = stored(a.id(), "phone_enc");
    List<ThrowingCallable> operations =
        List.of(
            () -> hmac().hmac(keyRef, phoneOf(a)),
            () -> hmac().matches(keyRef, phoneOf(a), "0".repeat(64)),
            () -> field().encrypt(binding, phoneOf(a)),
            () -> field().decrypt(binding, sealed),
            () -> image().encrypt(imageBinding, new byte[16]),
            () -> image().decrypt(imageBinding, sealed));
    for (ThrowingCallable operation : operations) {
      assertThatThrownBy(operation)
          .isInstanceOfSatisfying(
              SignerKeyUnavailableException.class,
              e ->
                  assertThat(e.reason())
                      .isEqualTo(SignerKeyUnavailableException.Reason.DOES_NOT_UNWRAP))
          .hasNoCause();
    }
  }

  // Texto cifrado movido com a mesma chave

  @Test
  void ciphertextMovedToAnotherColumnOfTheSameRowDoesNotOpen() throws Exception {
    Probe a = signerRow(UUID.randomUUID(), UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    byte[] phone = stored(a.id(), "phone_enc");

    attackerUpdates("UPDATE public.crypto_probe SET email_enc = phone_enc WHERE id = ?", a.id());

    assertAuthenticationFailure(
        () -> field().decrypt(a.binding("email_enc"), stored(a.id(), "email_enc")));
    assertThat(field().decrypt(a.binding("phone_enc"), phone)).isEqualTo(phoneOf(a));
  }

  @Test
  void ciphertextMovedToAnotherRowOfTheSameColumnDoesNotOpen() throws Exception {
    UUID organization = UUID.randomUUID();
    UUID account = UUID.randomUUID();
    Probe a = signerRow(organization, account, KeyEnvironment.PRODUCTION);
    // Outra linha do mesmo signatário: mesmo key_ref, outro id
    Probe sameOwner =
        new Probe(UUID.randomUUID(), organization, account, a.environment(), a.keyRef());
    try (Connection worker = fixture.worker().getConnection();
        PreparedStatement statement =
            worker.prepareStatement(
                "INSERT INTO public.crypto_probe (id, organization_id, account_id, environment,"
                    + " key_ref) VALUES (?, ?, ?, ?, ?)")) {
      statement.setObject(1, sameOwner.id());
      statement.setObject(2, organization);
      statement.setObject(3, account);
      statement.setString(4, a.environment().value());
      statement.setObject(5, a.keyRef());
      statement.executeUpdate();
    }

    attackerUpdates(
        "UPDATE public.crypto_probe SET phone_enc = (SELECT phone_enc FROM public.crypto_probe"
            + " WHERE id = ?) WHERE id = ?",
        a.id(),
        sameOwner.id());

    assertAuthenticationFailure(
        () -> field().decrypt(sameOwner.binding("phone_enc"), stored(sameOwner.id(), "phone_enc")));
    assertThat(field().decrypt(a.binding("phone_enc"), stored(a.id(), "phone_enc")))
        .isEqualTo(phoneOf(a));
  }

  @Test
  void ciphertextReadWithTheBindingOfAnotherAccountDoesNotOpen() throws Exception {
    Probe a = signerRow(UUID.randomUUID(), UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    attackerUpdates(
        "UPDATE public.crypto_probe SET account_id = ? WHERE id = ?", UUID.randomUUID(), a.id());
    Probe moved = read(a.id());

    assertThat(moved.accountId()).isNotEqualTo(a.accountId());
    assertAuthenticationFailure(
        () -> field().decrypt(moved.binding("phone_enc"), stored(a.id(), "phone_enc")));
    assertThat(field().decrypt(a.binding("phone_enc"), stored(a.id(), "phone_enc")))
        .isEqualTo(phoneOf(a));
  }

  @Test
  void ciphertextReadWithTheBindingOfAnotherOrganizationDoesNotOpen() throws Exception {
    Probe a = signerRow(UUID.randomUUID(), UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    attackerUpdates(
        "UPDATE public.crypto_probe SET organization_id = ? WHERE id = ?",
        UUID.randomUUID(),
        a.id());
    Probe moved = read(a.id());

    assertThat(moved.organizationId()).isNotEqualTo(a.organizationId());
    assertAuthenticationFailure(
        () -> field().decrypt(moved.binding("phone_enc"), stored(a.id(), "phone_enc")));
    assertThat(field().decrypt(a.binding("phone_enc"), stored(a.id(), "phone_enc")))
        .isEqualTo(phoneOf(a));
  }

  @ParameterizedTest(name = "{0} para o outro ambiente")
  @ValueSource(strings = {"production", "sandbox"})
  void ciphertextReadWithTheBindingOfTheOtherEnvironmentDoesNotOpen(String from) throws Exception {
    KeyEnvironment environment = KeyEnvironment.fromValue(from);
    Probe a = signerRow(UUID.randomUUID(), UUID.randomUUID(), environment);
    String other = environment == KeyEnvironment.PRODUCTION ? "sandbox" : "production";
    attackerUpdates("UPDATE public.crypto_probe SET environment = ? WHERE id = ?", other, a.id());
    Probe moved = read(a.id());

    assertThat(moved.environment().value()).isEqualTo(other);
    assertAuthenticationFailure(
        () -> field().decrypt(moved.binding("phone_enc"), stored(a.id(), "phone_enc")));
    assertThat(field().decrypt(a.binding("phone_enc"), stored(a.id(), "phone_enc")))
        .isEqualTo(phoneOf(a));
  }

  private static Probe read(UUID id) throws SQLException {
    try (Connection worker = fixture.worker().getConnection();
        PreparedStatement statement =
            worker.prepareStatement(
                "SELECT organization_id, account_id, environment, key_ref FROM public.crypto_probe"
                    + " WHERE id = ?")) {
      statement.setObject(1, id);
      try (ResultSet result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return new Probe(
            id,
            result.getObject(1, UUID.class),
            result.getObject(2, UUID.class),
            KeyEnvironment.fromValue(result.getString(3)),
            result.getObject(4, UUID.class));
      }
    }
  }

  // Chave destruída

  @ParameterizedTest(name = "relógio em {0}")
  @ValueSource(
      strings = {"2026-12-12T12:00:00Z", "2026-12-12T12:00:00.500Z", "2026-12-12T12:00:00.123456Z"})
  void afterDestructionEveryOperationFailsAtOnceHereAndAtSixtySecondsInTheOtherInstance(
      String start) throws Exception {
    MutableClock clock = new MutableClock(Instant.parse(start), ZoneOffset.UTC);
    List<byte[]> derived = Collections.synchronizedList(new ArrayList<>());
    KeyService destroyer =
        new KeyService(new JdbcSignerKeyRepository(fixture.keystoreApp()), fixture.kms(), clock);
    KeyService cached =
        new KeyService(new JdbcSignerKeyRepository(fixture.keystoreApp()), fixture.kms(), clock);
    Services here = new Services(new SubkeyLease(destroyer, (p, k) -> derived.add(k)));
    Services there = new Services(new SubkeyLease(cached, (p, k) -> derived.add(k)));
    UUID organization = UUID.randomUUID();
    UUID account = UUID.randomUUID();
    UUID keyRef = destroyer.create(account, KeyEnvironment.PRODUCTION);
    FieldBinding binding =
        new FieldBinding(
            KeyEnvironment.PRODUCTION,
            organization,
            account,
            keyRef,
            TABLE,
            "phone_enc",
            UUID.randomUUID());
    ImageBinding imageBinding =
        new ImageBinding(
            KeyEnvironment.PRODUCTION, organization, account, keyRef, UUID.randomUUID());
    String phone = "+5500900007777";
    byte[] picture = CryptoFixture.random(4096);
    String hmac = here.hmac.hmac(keyRef, phone);
    byte[] sealed = here.field.encrypt(binding, phone);
    byte[] sealedPicture = here.image.encrypt(imageBinding, picture);
    // A outra instância grava a chave no cache agora: só o cache dela a serve depois
    assertThat(there.hmac.hmac(keyRef, phone)).isEqualTo(hmac);

    fixture
        .destruction(destroyer)
        .destroy(
            keyRef,
            KeyEnvironment.PRODUCTION,
            DestructionReason.DATA_SUBJECT,
            clock.instant(),
            DestructionActor.platform());

    assertThat(fixture.keyPresent(keyRef)).isFalse();
    assertUnavailable(here, keyRef, binding, imageBinding, phone, hmac, sealed, sealedPicture);
    assertUnavailable(
        new Services(lease(fixture.keyService(clock))),
        keyRef,
        binding,
        imageBinding,
        phone,
        hmac,
        sealed,
        sealedPicture);

    clock.advance(Duration.ofSeconds(60).minusNanos(1_000));
    assertThat(there.hmac.hmac(keyRef, phone)).isEqualTo(hmac);
    assertThat(there.hmac.matches(keyRef, phone, hmac)).isTrue();
    assertThat(there.field.decrypt(binding, sealed)).isEqualTo(phone);
    assertThat(there.image.decrypt(imageBinding, sealedPicture)).isEqualTo(picture);
    assertThat(there.field.decrypt(binding, there.field.encrypt(binding, phone))).isEqualTo(phone);

    clock.advance(Duration.ofNanos(1_000));
    assertUnavailable(there, keyRef, binding, imageBinding, phone, hmac, sealed, sealedPicture);

    assertThat(derived).hasSizeGreaterThanOrEqualTo(10);
    assertThat(derived)
        .as("cada subchave derivada é zerada ao fim do uso")
        .allSatisfy(subkey -> assertThat(subkey).hasSize(32).containsOnly((byte) 0));
  }

  private record Services(TrailHmac hmac, FieldCrypto field, ImageCrypto image) {
    Services(SubkeyLease lease) {
      this(
          new TrailHmac(lease, TrailHmac.CONSTANT_TIME),
          new FieldCrypto(lease, FieldCrypto.DEFAULT_MAX_BYTES),
          new ImageCrypto(lease, ImageCrypto.DEFAULT_MAX_BYTES));
    }
  }

  private static void assertUnavailable(
      Services services,
      UUID keyRef,
      FieldBinding binding,
      ImageBinding imageBinding,
      String phone,
      String hmac,
      byte[] sealed,
      byte[] sealedPicture) {
    List<ThrowingCallable> operations =
        List.of(
            () -> services.hmac().hmac(keyRef, phone),
            () -> services.hmac().matches(keyRef, phone, hmac),
            () -> services.field().decrypt(binding, sealed),
            () -> services.field().encrypt(binding, phone),
            () -> services.image().decrypt(imageBinding, sealedPicture),
            () -> services.image().encrypt(imageBinding, new byte[8]));
    for (ThrowingCallable operation : operations) {
      assertThatThrownBy(operation)
          .isInstanceOfSatisfying(
              SignerKeyUnavailableException.class,
              e ->
                  assertThat(e.reason())
                      .isEqualTo(SignerKeyUnavailableException.Reason.DESTROYED_OR_ABSENT))
          .hasMessage("signer key is unavailable: destroyed or absent")
          .hasNoCause();
    }
  }

  // Latência

  @Test
  void latencyOfHmacAndCipherIsRecorded() {
    KeyService keys = keys();
    Services services = new Services(lease(keys));
    UUID keyRef = keys.create(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    FieldBinding binding =
        new FieldBinding(
            KeyEnvironment.PRODUCTION,
            UUID.randomUUID(),
            UUID.randomUUID(),
            keyRef,
            TABLE,
            "phone_enc",
            UUID.randomUUID());
    String value = "signer1234@example.com";
    byte[] sealed = services.field().encrypt(binding, value);
    long[] hmac = new long[2_000];
    long[] encrypt = new long[2_000];
    long[] decrypt = new long[2_000];
    for (int i = 0; i < 2_000; i++) {
      long t0 = System.nanoTime();
      services.hmac().hmac(keyRef, value);
      long t1 = System.nanoTime();
      services.field().encrypt(binding, value);
      long t2 = System.nanoTime();
      services.field().decrypt(binding, sealed);
      long t3 = System.nanoTime();
      hmac[i] = t1 - t0;
      encrypt[i] = t2 - t1;
      decrypt[i] = t3 - t2;
    }
    keys.evict(keyRef);
    long cold = System.nanoTime();
    services.hmac().hmac(keyRef, value);
    long coldNanos = System.nanoTime() - cold;
    // Registro, sem critério: mediana e p95 em microssegundos, com a chave em cache
    System.out.printf(
        Locale.ROOT,
        "latência (µs, mediana / p95): HMAC %s, cifra %s, decifra %s; HMAC com o keystore %.1f%n",
        percentiles(hmac),
        percentiles(encrypt),
        percentiles(decrypt),
        coldNanos / 1000.0);
  }

  private static String percentiles(long[] nanos) {
    long[] sorted = nanos.clone();
    Arrays.sort(sorted);
    return String.format(
        Locale.ROOT,
        "%.1f / %.1f",
        sorted[sorted.length / 2] / 1000.0,
        sorted[(int) Math.ceil(sorted.length * 0.95) - 1] / 1000.0);
  }

  private static void assertAuthenticationFailure(ThrowingCallable call) {
    assertThatThrownBy(call)
        .isInstanceOf(CiphertextAuthenticationException.class)
        .hasMessage("ciphertext does not authenticate with its binding")
        .hasNoCause();
  }

  /** Linha da {@code signer_key}, lida pelo administrador e regravada pelo atacante. */
  private record KeyRow(
      UUID keyRef, UUID accountId, String environment, byte[] wrapped, int kekVersion) {

    static KeyRow read(UUID keyRef) throws SQLException {
      try (Connection admin = fixture.keystore().admin();
          PreparedStatement statement =
              admin.prepareStatement(
                  "SELECT account_id, environment, wrapped_key, kek_version FROM signer_key"
                      + " WHERE key_ref = ?")) {
        statement.setObject(1, keyRef);
        try (ResultSet result = statement.executeQuery()) {
          assertThat(result.next()).isTrue();
          return new KeyRow(
              keyRef,
              result.getObject(1, UUID.class),
              result.getString(2),
              result.getBytes(3),
              result.getInt(4));
        }
      }
    }

    KeyRow withKeyRef(UUID other) {
      return new KeyRow(other, accountId, environment, wrapped, kekVersion);
    }

    KeyRow withAccount(UUID other) {
      return new KeyRow(keyRef, other, environment, wrapped, kekVersion);
    }

    KeyRow withEnvironment(String other) {
      return new KeyRow(keyRef, accountId, other, wrapped, kekVersion);
    }

    /** Cópia gravada pelo próprio {@code ks_app}, que tem {@code INSERT} na tabela. */
    void insertAsKsApp() throws SQLException {
      try (Connection app = fixture.keystoreApp().getConnection()) {
        insert(app);
      }
    }

    /** Troca a linha pelo dono das tabelas: o {@code ks_app} não tem {@code DELETE}. */
    void replaceWith(KeyRow next) throws SQLException {
      try (Connection owner = fixture.keystore().connectAs("ks_migrator")) {
        owner.setAutoCommit(false);
        try (PreparedStatement delete =
            owner.prepareStatement("DELETE FROM signer_key WHERE key_ref = ?")) {
          delete.setObject(1, keyRef);
          assertThat(delete.executeUpdate()).isEqualTo(1);
        }
        next.insert(owner);
        owner.commit();
      }
    }

    private void insert(Connection connection) throws SQLException {
      try (PreparedStatement statement =
          connection.prepareStatement(
              "INSERT INTO signer_key"
                  + " (key_ref, account_id, environment, wrapped_key, kek_version, created_at)"
                  + " VALUES (?, ?, ?, ?, ?, ?)")) {
        statement.setObject(1, keyRef);
        statement.setObject(2, accountId);
        statement.setString(3, environment);
        statement.setBytes(4, wrapped);
        statement.setInt(5, kekVersion);
        statement.setTimestamp(6, Timestamp.from(CLOCK.instant()));
        statement.executeUpdate();
      }
    }
  }
}
