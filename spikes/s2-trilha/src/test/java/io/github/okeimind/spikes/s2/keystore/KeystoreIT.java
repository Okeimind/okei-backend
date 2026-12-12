package io.github.okeimind.spikes.s2.keystore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.spikes.s2.KeystoreDatabase;
import io.github.okeimind.spikes.s2.SimulatedClock;
import io.github.okeimind.spikes.s2.TrailDatabase;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Keystore numa segunda instância {@code postgres:18}: separação das credenciais, tabelas, embrulho
 * com AAD, KEK de dados embrulhada pelo KMS e validade dos caches.
 */
class KeystoreIT {

  private static TrailDatabase main;
  private static KeystoreDatabase keystoreDb;
  private static InMemoryKms kms;
  private static SimulatedClock clock;

  @BeforeAll
  static void setUp() throws SQLException {
    main = TrailDatabase.shared();
    keystoreDb = KeystoreDatabase.shared();
    kms = new InMemoryKms();
    clock = new SimulatedClock(Instant.parse("2026-12-12T09:00:00Z"));
    try (Connection ks = keystoreDb.app()) {
      new Keystore(kms, clock).ensureDataKey(ks);
    }
  }

  private static UUID newKey(Keystore keystore, UUID accountId) throws SQLException {
    try (Connection ks = keystoreDb.app()) {
      return keystore.createSignerKey(ks, accountId, "production");
    }
  }

  private static byte[] unwrap(Keystore keystore, UUID keyRef) throws SQLException {
    try (Connection ks = keystoreDb.app()) {
      return keystore.unwrap(ks, keyRef);
    }
  }

  private static List<String> columns(Connection connection, String table) throws SQLException {
    List<String> names = new ArrayList<>();
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT column_name FROM information_schema.columns"
                + " WHERE table_schema = 'public' AND table_name = ? ORDER BY ordinal_position")) {
      statement.setString(1, table);
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          names.add(result.getString(1));
        }
      }
    }
    return names;
  }

  private static long roles(Connection admin, String pattern) throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement("SELECT count(*) FROM pg_roles WHERE rolname LIKE ?")) {
      statement.setString(1, pattern);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getLong(1);
      }
    }
  }

  @Test
  void keystoreRunsInASeparateInstanceWithItsOwnCredentials() throws SQLException {
    assertThat(keystoreDb.container().getContainerId())
        .isNotEqualTo(main.container().getContainerId());
    assertThat(keystoreDb.container().getUsername()).isNotEqualTo(main.container().getUsername());

    // Os papéis de um cluster não existem no outro
    try (Connection ksAdmin = keystoreDb.admin();
        Connection mainAdmin = main.admin()) {
      assertThat(roles(ksAdmin, "app\\_%")).isZero();
      assertThat(roles(ksAdmin, "ks\\_%")).isEqualTo(2);
      assertThat(roles(mainAdmin, "ks\\_%")).isZero();
    }

    // A credencial de runtime do keystore não abre o banco principal
    assertThatThrownBy(
            () -> DriverManager.getConnection(main.jdbcUrl(), "ks_app", keystoreDb.appPassword()))
        .isInstanceOf(SQLException.class);
    // E o papel de runtime do keystore não alcança o banco principal nem pelo cluster
    try (Connection ks = keystoreDb.app();
        Statement statement = ks.createStatement();
        ResultSet result =
            statement.executeQuery("SELECT count(*) FROM pg_database WHERE datname = 'okei'")) {
      result.next();
      assertThat(result.getLong(1)).isZero();
    }
  }

  @Test
  void keystoreHasTheThreeTablesAndSignerKeyHasNoPersonalData() throws SQLException {
    try (Connection ks = keystoreDb.admin()) {
      assertThat(columns(ks, "kek"))
          .containsExactly("version", "wrapped_data_key", "created_at", "retired_at");
      assertThat(columns(ks, "signer_key"))
          .containsExactly(
              "key_ref", "account_id", "environment", "wrapped_key", "kek_version", "created_at");
      assertThat(columns(ks, "tombstone_log")).containsExactly("key_ref", "destroyed_at");
    }
  }

  @Test
  void tombstoneLogOnlyAcceptsInserts() throws SQLException {
    UUID keyRef = UUID.randomUUID();
    try (Connection ks = keystoreDb.app();
        Statement statement = ks.createStatement()) {
      statement.execute(
          "INSERT INTO tombstone_log (key_ref, destroyed_at) VALUES ('" + keyRef + "', now())");
      assertThatThrownBy(() -> statement.execute("DELETE FROM tombstone_log"))
          .isInstanceOf(SQLException.class);
      assertThatThrownBy(() -> statement.execute("UPDATE tombstone_log SET destroyed_at = now()"))
          .isInstanceOf(SQLException.class);
    }
    // Nem o administrador, que ignora os grants, altera a tabela: o gatilho recusa
    try (Connection admin = keystoreDb.admin();
        Statement statement = admin.createStatement()) {
      assertThatThrownBy(
              () -> statement.execute("DELETE FROM tombstone_log WHERE key_ref = '" + keyRef + "'"))
          .isInstanceOf(SQLException.class)
          .hasMessageContaining("append-only");
      assertThatThrownBy(() -> statement.execute("TRUNCATE tombstone_log"))
          .isInstanceOf(SQLException.class)
          .hasMessageContaining("append-only");
    }
  }

  @Test
  void wrappedKeyRoundTripsAndAnotherInstanceUnwrapsTheSameKey() throws SQLException {
    Keystore writer = new Keystore(kms, clock);
    UUID accountId = UUID.randomUUID();
    UUID keyRef = newKey(writer, accountId);

    byte[] first = unwrap(writer, keyRef);
    byte[] fromAnotherInstance = unwrap(new Keystore(kms, clock), keyRef);
    assertThat(first).hasSize(32);
    assertThat(Arrays.equals(first, fromAnotherInstance)).isTrue();

    // A coluna guarda nonce, cifrado e tag; nunca a chave em claro
    try (Connection ks = keystoreDb.admin();
        PreparedStatement statement =
            ks.prepareStatement("SELECT wrapped_key FROM signer_key WHERE key_ref = ?")) {
      statement.setObject(1, keyRef);
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        byte[] stored = result.getBytes(1);
        assertThat(stored).hasSize(12 + 32 + 16);
        assertThat(indexOf(stored, first)).isEqualTo(-1);
      }
    }
  }

  @Test
  void wrappedKeyCopiedToAnotherKeyRefOrAccountIsRefused() throws SQLException {
    UUID accountId = UUID.randomUUID();
    UUID keyRef = newKey(new Keystore(kms, clock), accountId);
    UUID otherRef = UUID.randomUUID();
    UUID otherAccountRef = UUID.randomUUID();
    UUID otherAccount = UUID.randomUUID();

    // Atacante com escrita no keystore copia a linha para outro key_ref e para outra conta
    try (Connection admin = keystoreDb.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "INSERT INTO signer_key"
                    + " (key_ref, account_id, environment, wrapped_key, kek_version, created_at)"
                    + " SELECT ?, ?, environment, wrapped_key, kek_version, created_at"
                    + " FROM signer_key WHERE key_ref = ?")) {
      statement.setObject(1, otherRef);
      statement.setObject(2, accountId);
      statement.setObject(3, keyRef);
      statement.executeUpdate();
      statement.setObject(1, otherAccountRef);
      statement.setObject(2, otherAccount);
      statement.setObject(3, keyRef);
      statement.executeUpdate();
    }

    Keystore reader = new Keystore(kms, clock);
    assertThat(unwrap(reader, keyRef)).hasSize(32);
    assertThatThrownBy(() -> unwrap(reader, otherRef))
        .isInstanceOf(Aead.AeadFailureException.class);
    assertThatThrownBy(() -> unwrap(reader, otherAccountRef))
        .isInstanceOf(Aead.AeadFailureException.class);

    // A própria linha com a conta trocada também falha
    try (Connection admin = keystoreDb.admin();
        PreparedStatement statement =
            admin.prepareStatement("UPDATE signer_key SET account_id = ? WHERE key_ref = ?")) {
      statement.setObject(1, otherAccount);
      statement.setObject(2, keyRef);
      statement.executeUpdate();
    }
    assertThatThrownBy(() -> unwrap(new Keystore(kms, clock), keyRef))
        .isInstanceOf(Aead.AeadFailureException.class);
  }

  @Test
  void dataKeyIsStoredWrappedAndOnlyTheKmsUnwrapsIt() throws SQLException {
    try (Connection ks = keystoreDb.admin();
        Statement statement = ks.createStatement();
        ResultSet result =
            statement.executeQuery("SELECT version, wrapped_data_key, retired_at FROM kek")) {
      assertThat(result.next()).isTrue();
      assertThat(result.getInt(1)).isEqualTo(Keystore.ACTIVE_KEK_VERSION);
      assertThat(result.getBytes(2)).hasSize(12 + 32 + 16);
      assertThat(result.getObject(3)).isNull();
      assertThat(result.next()).isFalse();
    }

    // Com outro KMS (outra chave mestra), a KEK de dados não abre e nenhuma chave sai
    UUID keyRef = newKey(new Keystore(kms, clock), UUID.randomUUID());
    assertThatThrownBy(() -> unwrap(new Keystore(new InMemoryKms(), clock), keyRef))
        .isInstanceOf(Aead.AeadFailureException.class);
  }

  @Test
  void cachedKeyIsServedForSixtySecondsAndThenUnwrappedAgain() throws SQLException {
    SimulatedClock local = new SimulatedClock(Instant.parse("2026-12-12T09:00:00Z"));
    UUID keyRef = newKey(new Keystore(kms, local), UUID.randomUUID());
    Keystore keystore = new Keystore(kms, local);
    long kmsBefore = kms.decryptCalls();

    byte[] first = unwrap(keystore, keyRef);
    assertThat(keystore.signerKeyReads()).isEqualTo(1);
    assertThat(kms.decryptCalls() - kmsBefore).isEqualTo(1);

    local.advance(Duration.ofSeconds(59).plusMillis(999));
    byte[] cached = unwrap(keystore, keyRef);
    assertThat(keystore.signerKeyReads()).isEqualTo(1);
    assertThat(kms.decryptCalls() - kmsBefore).isEqualTo(1);
    assertThat(Arrays.equals(first, cached)).isTrue();

    local.advance(Duration.ofMillis(1));
    byte[] again = unwrap(keystore, keyRef);
    // Depois de 60 s, a chave e a KEK de dados são desembrulhadas de novo
    assertThat(keystore.signerKeyReads()).isEqualTo(2);
    assertThat(kms.decryptCalls() - kmsBefore).isEqualTo(2);
    assertThat(Arrays.equals(first, again)).isTrue();
  }

  private static int indexOf(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }
}
