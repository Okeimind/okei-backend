package io.github.okeimind.privacy;

import io.github.okeimind.privacy.internal.keys.Aead;
import io.github.okeimind.privacy.internal.keys.KeyCache;
import io.github.okeimind.privacy.internal.keys.KeyWrapping;
import io.github.okeimind.privacy.internal.keys.SignerKeyRepository;
import io.github.okeimind.privacy.internal.keys.SignerKeyRepository.StoredDataKey;
import io.github.okeimind.privacy.internal.keys.SignerKeyRepository.StoredSignerKey;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;

/**
 * Chave de cada signatário no keystore separado: gera, embrulha, desembrulha e deriva as subchaves.
 *
 * <p>A chave tem 32 bytes de {@link SecureRandom} e um {@code key_ref} UUID aleatório (versão 4),
 * nunca derivado de dado do signatário. O embrulho é AES-256-GCM com nonce aleatório de 12 bytes e
 * tag de 16; a coluna guarda {@code nonce || cifrado || tag}, 60 bytes. A AAD é {@code key_ref ||
 * account_id || ambiente}: 16 bytes de cada UUID e o byte fixo do ambiente. A KEK de dados é gerada
 * pelo KMS e guardada embrulhada em {@code kek}, com a versão no contexto.
 *
 * <p>Dois caches de 60 s contados da gravação, sem renovação na leitura: a chave do signatário por
 * {@code key_ref} e a KEK de dados por versão. Com a chave em cache, a leitura não vai ao keystore
 * nem ao KMS. A varredura agendada ({@link #sweepCaches}) remove e zera o que venceu, e {@link
 * #evict} retira uma chave na hora.
 */
public final class KeyService {

  public static final Duration CACHE_TTL = KeyCache.TTL;

  private static final SecureRandom RANDOM = new SecureRandom();

  private final SignerKeyRepository repository;
  private final KmsPort kms;
  private final Clock clock;
  private final KeyCache<UUID> signerKeys;
  private final KeyCache<Integer> dataKeys;

  public KeyService(SignerKeyRepository repository, KmsPort kms, Clock clock) {
    this.repository = repository;
    this.kms = kms;
    this.clock = clock;
    this.signerKeys = new KeyCache<>(clock);
    this.dataKeys = new KeyCache<>(clock);
  }

  /**
   * Gera a chave de um signatário da conta, embrulha com a KEK de dados ativa e grava no keystore.
   *
   * @return o {@code key_ref} opaco
   */
  public UUID create(UUID accountId, KeyEnvironment environment) {
    UUID keyRef = UUID.randomUUID();
    byte[] signerKey = new byte[Aead.KEY_BYTES];
    RANDOM.nextBytes(signerKey);
    StoredDataKey active = activeDataKey();
    byte[] dataKey = dataKey(active);
    try {
      byte[] wrapped =
          Aead.encrypt(
              Aead.key(dataKey),
              signerKey,
              KeyWrapping.signerKeyAad(keyRef, accountId, environment));
      repository.insertSignerKey(
          new StoredSignerKey(keyRef, accountId, environment, wrapped, active.version()),
          clock.instant());
      return keyRef;
    } finally {
      Arrays.fill(signerKey, (byte) 0);
      Arrays.fill(dataKey, (byte) 0);
    }
  }

  /**
   * Subchaves do signatário, da chave em cache ou desembrulhada da linha do keystore.
   *
   * @throws SignerKeyNotFoundException se a linha não existe
   * @throws KeyUnwrapException se a linha não abre com o próprio {@code key_ref}, conta e ambiente,
   *     ou se a KEK não abre neste KMS
   */
  public SignerSubkeys subkeys(UUID keyRef) {
    byte[] signerKey = signerKey(keyRef);
    try {
      return SignerSubkeys.derive(signerKey);
    } finally {
      Arrays.fill(signerKey, (byte) 0);
    }
  }

  /** Retira a chave do cache desta instância e zera os bytes guardados. */
  public void evict(UUID keyRef) {
    signerKeys.remove(keyRef);
  }

  /**
   * Retira de vez a chave destruída do cache desta instância: zera a entrada e recusa a gravação de
   * uma leitura do keystore que começou antes desta chamada.
   */
  public void retire(UUID keyRef) {
    signerKeys.retire(keyRef);
  }

  /** Remove e zera as entradas vencidas dos dois caches. */
  public void sweepCaches() {
    signerKeys.sweep();
    dataKeys.sweep();
  }

  /** Quantas chaves de signatário estão no cache desta instância, vencidas ou não. */
  int cachedSignerKeys() {
    return signerKeys.size();
  }

  /** Esvazia e zera os dois caches, como no fim da instância. */
  public void clearCaches() {
    signerKeys.clear();
    dataKeys.clear();
  }

  private byte[] signerKey(UUID keyRef) {
    Optional<byte[]> cached = signerKeys.get(keyRef);
    if (cached.isPresent()) {
      return cached.get();
    }
    long ticket = signerKeys.ticket();
    StoredSignerKey row = repository.signerKey(keyRef).orElseThrow(SignerKeyNotFoundException::new);
    StoredDataKey stored =
        repository
            .dataKey(row.kekVersion())
            .orElseThrow(() -> new KeyUnwrapException(KeyUnwrapException.Stage.DATA_KEY));
    byte[] dataKey = dataKey(stored);
    byte[] signerKey;
    try {
      signerKey =
          Aead.decrypt(
              Aead.key(dataKey),
              row.wrapped(),
              KeyWrapping.signerKeyAad(keyRef, row.accountId(), row.environment()));
    } catch (Aead.AeadFailureException e) {
      throw new KeyUnwrapException(KeyUnwrapException.Stage.SIGNER_KEY);
    } finally {
      Arrays.fill(dataKey, (byte) 0);
    }
    signerKeys.put(keyRef, signerKey.clone(), ticket);
    return signerKey;
  }

  /** KEK de dados ativa; cria a versão 1 no primeiro uso, se nenhuma instância criou antes. */
  private StoredDataKey activeDataKey() {
    Optional<StoredDataKey> active = repository.activeDataKey();
    if (active.isPresent()) {
      return active.get();
    }
    GeneratedDataKey generated = kms.generateDataKey(KeyWrapping.dataKeyContext(1));
    try {
      repository.insertDataKeyIfAbsent(1, generated.wrapped(), clock.instant());
    } finally {
      generated.destroy();
    }
    return repository
        .activeDataKey()
        .orElseThrow(() -> new KeyUnwrapException(KeyUnwrapException.Stage.DATA_KEY));
  }

  /** Cópia da KEK de dados em claro, do cache ou do KMS. Quem recebe zera o array. */
  private byte[] dataKey(StoredDataKey stored) {
    Optional<byte[]> cached = dataKeys.get(stored.version());
    if (cached.isPresent()) {
      return cached.get();
    }
    byte[] dataKey;
    try {
      dataKey = kms.unwrapDataKey(stored.wrapped(), KeyWrapping.dataKeyContext(stored.version()));
    } catch (KmsException e) {
      throw new KeyUnwrapException(KeyUnwrapException.Stage.DATA_KEY);
    }
    if (dataKey.length != Aead.KEY_BYTES) {
      Arrays.fill(dataKey, (byte) 0);
      throw new KeyUnwrapException(KeyUnwrapException.Stage.DATA_KEY);
    }
    dataKeys.put(stored.version(), dataKey.clone());
    return dataKey;
  }

  @Override
  public String toString() {
    return "KeyService";
  }
}
