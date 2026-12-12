package io.github.okeimind.spikes.s2.keystore;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.SecretKey;

/**
 * Chaves de signatário no keystore separado, pela conexão do chamador com o papel {@code ks_app}.
 *
 * <p>A chave do signatário tem 32 bytes aleatórios e é guardada embrulhada com AES-256-GCM pela KEK
 * de dados da versão ativa, com AAD {@code key_ref || account_id} (16 bytes cada, na ordem do
 * UUID). A KEK de dados fica na tabela {@code kek} embrulhada pelo {@link InMemoryKms}.
 *
 * <p>Dois caches em memória, com validade de 60 s pelo {@link Clock} injetado: a chave do
 * signatário desembrulhada, por {@code key_ref}, e a KEK de dados desembrulhada, por versão. Uma
 * chave destruída por outra instância continua no cache desta até a validade acabar.
 */
public final class Keystore {

  public static final Duration CACHE_TTL = Duration.ofSeconds(60);
  public static final int ACTIVE_KEK_VERSION = 1;

  private static final SecureRandom RANDOM = new SecureRandom();

  private final InMemoryKms kms;
  private final Clock clock;
  private final TtlCache<UUID, byte[]> signerKeys;
  private final TtlCache<Integer, SecretKey> dataKeys;
  private final AtomicLong signerKeyReads = new AtomicLong();

  public Keystore(InMemoryKms kms, Clock clock) {
    this.kms = Objects.requireNonNull(kms, "kms");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.signerKeys = new TtlCache<>(clock, CACHE_TTL);
    this.dataKeys = new TtlCache<>(clock, CACHE_TTL);
  }

  /** Cria a KEK de dados da versão ativa, se ainda não existe. */
  public void ensureDataKey(Connection keystore) throws SQLException {
    InMemoryKms.DataKey dataKey = kms.generateDataKey(ACTIVE_KEK_VERSION);
    try (PreparedStatement statement =
        keystore.prepareStatement(
            "INSERT INTO kek (version, wrapped_data_key, created_at) VALUES (?, ?, ?)"
                + " ON CONFLICT (version) DO NOTHING")) {
      statement.setInt(1, ACTIVE_KEK_VERSION);
      statement.setBytes(2, dataKey.wrapped());
      statement.setTimestamp(3, Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MILLIS)));
      statement.executeUpdate();
    }
  }

  /** Gera e grava a chave de um signatário da conta. Devolve o {@code key_ref} opaco. */
  public UUID createSignerKey(Connection keystore, UUID accountId, String environment)
      throws SQLException {
    UUID keyRef = UUID.randomUUID();
    byte[] signerKey = new byte[Aead.KEY_BYTES];
    RANDOM.nextBytes(signerKey);
    byte[] wrapped =
        Aead.encrypt(dataKey(keystore, ACTIVE_KEK_VERSION), signerKey, aad(keyRef, accountId));
    try (PreparedStatement statement =
        keystore.prepareStatement(
            "INSERT INTO signer_key"
                + " (key_ref, account_id, environment, wrapped_key, kek_version, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?)")) {
      statement.setObject(1, keyRef);
      statement.setObject(2, accountId);
      statement.setString(3, environment);
      statement.setBytes(4, wrapped);
      statement.setInt(5, ACTIVE_KEK_VERSION);
      statement.setTimestamp(6, Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MILLIS)));
      statement.executeUpdate();
    }
    return keyRef;
  }

  /**
   * Chave do signatário em claro, do cache ou desembrulhada da linha de {@code signer_key}.
   *
   * @throws SignerKeyUnavailableException se a linha não existe (chave destruída ou nunca criada)
   * @throws Aead.AeadFailureException se a linha não confere com a AAD (key_ref ou conta trocados)
   */
  public byte[] unwrap(Connection keystore, UUID keyRef) throws SQLException {
    Optional<byte[]> cached = signerKeys.get(keyRef);
    if (cached.isPresent()) {
      return cached.get().clone();
    }
    signerKeyReads.incrementAndGet();
    UUID accountId;
    byte[] wrapped;
    int kekVersion;
    try (PreparedStatement statement =
        keystore.prepareStatement(
            "SELECT account_id, wrapped_key, kek_version FROM signer_key WHERE key_ref = ?")) {
      statement.setObject(1, keyRef);
      try (ResultSet result = statement.executeQuery()) {
        if (!result.next()) {
          throw new SignerKeyUnavailableException();
        }
        accountId = result.getObject(1, UUID.class);
        wrapped = result.getBytes(2);
        kekVersion = result.getInt(3);
      }
    }
    byte[] signerKey = Aead.decrypt(dataKey(keystore, kekVersion), wrapped, aad(keyRef, accountId));
    signerKeys.put(keyRef, signerKey.clone());
    return signerKey;
  }

  public SignerSubkeys subkeys(Connection keystore, UUID keyRef) throws SQLException {
    return SignerSubkeys.derive(unwrap(keystore, keyRef));
  }

  /** Tira a chave do cache desta instância. */
  public void evict(UUID keyRef) {
    signerKeys.evict(keyRef);
  }

  /** Esvazia os dois caches, como numa instância que acabou de subir. */
  public void clearCaches() {
    signerKeys.clear();
    dataKeys.clear();
  }

  /** Quantas vezes uma chave de signatário foi lida do keystore, sem contar o cache. */
  public long signerKeyReads() {
    return signerKeyReads.get();
  }

  /** Todos os {@code key_ref} presentes em {@code signer_key}. */
  public static List<UUID> keyRefs(Connection keystore) throws SQLException {
    List<UUID> refs = new ArrayList<>();
    try (PreparedStatement statement =
            keystore.prepareStatement("SELECT key_ref FROM signer_key ORDER BY key_ref");
        ResultSet result = statement.executeQuery()) {
      while (result.next()) {
        refs.add(result.getObject(1, UUID.class));
      }
    }
    return refs;
  }

  /** AAD do embrulho: {@code key_ref || account_id}, 16 bytes cada. */
  static byte[] aad(UUID keyRef, UUID accountId) {
    return ByteBuffer.allocate(32)
        .putLong(keyRef.getMostSignificantBits())
        .putLong(keyRef.getLeastSignificantBits())
        .putLong(accountId.getMostSignificantBits())
        .putLong(accountId.getLeastSignificantBits())
        .array();
  }

  private SecretKey dataKey(Connection keystore, int version) throws SQLException {
    Optional<SecretKey> cached = dataKeys.get(version);
    if (cached.isPresent()) {
      return cached.get();
    }
    byte[] wrapped;
    try (PreparedStatement statement =
        keystore.prepareStatement("SELECT wrapped_data_key FROM kek WHERE version = ?")) {
      statement.setInt(1, version);
      try (ResultSet result = statement.executeQuery()) {
        if (!result.next()) {
          throw new IllegalStateException("data key version not found");
        }
        wrapped = result.getBytes(1);
      }
    }
    SecretKey key = Aead.key(kms.decryptDataKey(version, wrapped));
    dataKeys.put(version, key);
    return key;
  }

  /** A linha da chave não existe no keystore: destruída, ou nunca criada. */
  public static final class SignerKeyUnavailableException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    SignerKeyUnavailableException() {
      super("signer key not available in the keystore");
    }
  }
}
