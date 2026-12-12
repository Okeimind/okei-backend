package io.github.okeimind.spikes.s2.shred;

import io.github.okeimind.spikes.s2.KeystoreDatabase;
import io.github.okeimind.spikes.s2.SimulatedClock;
import io.github.okeimind.spikes.s2.TestEvents;
import io.github.okeimind.spikes.s2.TrailDatabase;
import io.github.okeimind.spikes.s2.jcs.JsonText;
import io.github.okeimind.spikes.s2.keystore.InMemoryKms;
import io.github.okeimind.spikes.s2.keystore.Keystore;
import io.github.okeimind.spikes.s2.keystore.SignerSubkeys;
import io.github.okeimind.spikes.s2.signer.Signers;
import io.github.okeimind.spikes.s2.trail.AuditTrail;
import io.github.okeimind.spikes.s2.trail.TenantRef;
import io.github.okeimind.spikes.s2.worm.WormStore;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Montagem dos testes de destruição e de restauração: banco principal, keystore, WORM, KMS, relógio
 * simulado, um tenant com um escopo de trilha e os signatários de teste.
 *
 * <p>Telefones de teste são gerados por código, com o DDD 00, que não existe: {@code +55009}
 * seguido de 8 dígitos. O espaço da força bruta são os 10 mil números de {@code +5500900000000} a
 * {@code +5500900009999}.
 */
final class ShredFixture {

  static final int PHONE_SPACE = 10_000;

  final TrailDatabase main;
  final KeystoreDatabase keystoreDb;
  final InMemoryKms kms;
  final SimulatedClock clock;
  final WormStore wormStore;
  final WormTombstones worm;
  final Keystore keystore;
  final AuditTrail trail;
  final Signers signers;
  final TenantRef tenant;
  final String scope;

  private ShredFixture(
      TrailDatabase main,
      KeystoreDatabase keystoreDb,
      InMemoryKms kms,
      SimulatedClock clock,
      WormStore wormStore,
      TenantRef tenant,
      String scope) {
    this.main = main;
    this.keystoreDb = keystoreDb;
    this.kms = kms;
    this.clock = clock;
    this.wormStore = wormStore;
    this.worm = new WormTombstones(wormStore);
    this.keystore = new Keystore(kms, clock);
    this.trail = new AuditTrail(clock);
    this.signers = new Signers(keystore, trail);
    this.tenant = tenant;
    this.scope = scope;
  }

  /** Montagem nova, com KMS, WORM e tenant próprios. Cria a KEK de dados e o escopo da trilha. */
  static ShredFixture create(TrailDatabase main, KeystoreDatabase keystoreDb) throws SQLException {
    ShredFixture fixture =
        new ShredFixture(
            main,
            keystoreDb,
            new InMemoryKms(),
            new SimulatedClock(Instant.parse("2026-12-12T10:00:00Z")),
            new WormStore(newWormDirectory()),
            TestEvents.newTenant(),
            TestEvents.newEnvelopeScope());
    try (Connection ks = keystoreDb.app()) {
      fixture.keystore.ensureDataKey(ks);
    }
    try (Connection api = main.apiTransaction(fixture.tenant)) {
      fixture.trail.openScope(api, fixture.tenant, fixture.scope);
      api.commit();
    }
    return fixture;
  }

  /**
   * A mesma montagem (KMS, relógio, WORM e tenant) apontada para outros bancos, como depois de uma
   * restauração, com caches vazios, como numa instância que acabou de subir.
   */
  ShredFixture at(TrailDatabase otherMain, KeystoreDatabase otherKeystore) {
    return new ShredFixture(otherMain, otherKeystore, kms, clock, wormStore, tenant, scope);
  }

  /** A mesma montagem com outro WORM, para os casos em que o WORM não tem as lápides. */
  ShredFixture withWorm(WormStore otherWorm) {
    return new ShredFixture(main, keystoreDb, kms, clock, otherWorm, tenant, scope);
  }

  static Path newWormDirectory() {
    return Path.of(System.getProperty("okei.spike.output", "target/s2-output"))
        .resolveSibling("s2-worm")
        .resolve(UUID.randomUUID().toString());
  }

  static String phone(int index) {
    return String.format(Locale.ROOT, "+5500900%06d", index);
  }

  static String name(int index) {
    return "Pessoa Teste " + index;
  }

  Signers.Created createSigner(int phoneIndex) throws SQLException {
    try (Connection api = main.apiTransaction(tenant);
        Connection ks = keystoreDb.app()) {
      Signers.Created created =
          signers.create(api, ks, tenant, scope, name(phoneIndex), phone(phoneIndex));
      api.commit();
      return created;
    }
  }

  KeyShredder shredder(KeyShredder.StepListener listener) {
    return new KeyShredder(
        clock, worm, () -> main.connectAs("app_worker"), keystoreDb::app, keystore, listener);
  }

  KeyShredder shredder() {
    return shredder(KeyShredder.StepListener.NONE);
  }

  TombstoneUnion union() throws SQLException {
    try (Connection mainWorker = main.connectAs("app_worker");
        Connection ks = keystoreDb.app()) {
      return TombstoneUnion.collect(mainWorker, ks, worm);
    }
  }

  java.util.Set<UUID> destroyedKeysStillInKeystore() throws SQLException {
    TombstoneUnion union = union();
    try (Connection ks = keystoreDb.app()) {
      return union.destroyedKeysStillInKeystore(ks);
    }
  }

  int reapplyUnion() throws SQLException {
    TombstoneUnion union = union();
    try (Connection ks = keystoreDb.app()) {
      return union.reapply(ks);
    } finally {
      keystore.clearCaches();
    }
  }

  byte[] unwrap(UUID keyRef) throws SQLException {
    try (Connection ks = keystoreDb.app()) {
      return keystore.unwrap(ks, keyRef);
    }
  }

  /** Desembrulha com uma instância nova, sem cache. */
  byte[] unwrapFresh(UUID keyRef) throws SQLException {
    try (Connection ks = keystoreDb.app()) {
      return new Keystore(kms, clock).unwrap(ks, keyRef);
    }
  }

  boolean keyPresent(UUID keyRef) throws SQLException {
    return exists(keystoreDb.admin(), "SELECT 1 FROM signer_key WHERE key_ref = ?", keyRef);
  }

  boolean logTombstone(UUID keyRef) throws SQLException {
    return exists(keystoreDb.admin(), "SELECT 1 FROM tombstone_log WHERE key_ref = ?", keyRef);
  }

  boolean mainTombstone(UUID keyRef) throws SQLException {
    return exists(main.admin(), "SELECT 1 FROM signer_key_tombstone WHERE key_ref = ?", keyRef);
  }

  boolean wormTombstone(UUID keyRef) {
    return worm.exists(keyRef);
  }

  /** HMAC do telefone gravado no evento {@code signer.created}, lido pelo administrador. */
  String phoneHmacInTrail(UUID signerId) throws SQLException {
    try (Connection admin = main.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT data::text FROM audit_event WHERE scope = ? AND event_type = ?"
                    + " AND data->>'signer_id' = ?")) {
      statement.setString(1, scope);
      statement.setString(2, Signers.CREATED_EVENT);
      statement.setString(3, signerId.toString());
      try (ResultSet result = statement.executeQuery()) {
        if (!result.next()) {
          throw new IllegalStateException("signer event not found");
        }
        return String.valueOf(JsonText.parseObject(result.getString(1)).get("phone_hmac"));
      }
    }
  }

  /** Campos cifrados do signatário no banco principal, lidos pelo administrador. */
  byte[][] encryptedFields(UUID signerId) throws SQLException {
    try (Connection admin = main.admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT name_enc, phone_enc FROM signer WHERE id = ?")) {
      statement.setObject(1, signerId);
      try (ResultSet result = statement.executeQuery()) {
        if (!result.next()) {
          throw new IllegalStateException("signer not found");
        }
        return new byte[][] {result.getBytes(1), result.getBytes(2)};
      }
    }
  }

  /**
   * Subchaves de HMAC de todas as chaves da conta que um atacante com o keystore inteiro e o KMS
   * consegue desembrulhar.
   */
  List<byte[]> attackerHmacKeys() throws SQLException {
    List<byte[]> keys = new ArrayList<>();
    Keystore attacker = new Keystore(kms, clock);
    try (Connection admin = keystoreDb.admin();
        PreparedStatement statement =
            admin.prepareStatement("SELECT key_ref FROM signer_key WHERE account_id = ?")) {
      statement.setObject(1, tenant.accountId());
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          UUID keyRef = result.getObject(1, UUID.class);
          keys.add(SignerSubkeys.derive(attacker.unwrap(admin, keyRef)).trailHmac());
        }
      }
    }
    return keys;
  }

  private static boolean exists(Connection connection, String sql, UUID keyRef)
      throws SQLException {
    try (connection;
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setObject(1, keyRef);
      try (ResultSet result = statement.executeQuery()) {
        return result.next();
      }
    }
  }
}
