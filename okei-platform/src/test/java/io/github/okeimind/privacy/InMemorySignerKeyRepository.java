package io.github.okeimind.privacy;

import io.github.okeimind.privacy.internal.keys.SignerKeyRepository;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Duplo de teste do repositório do keystore, em memória, para os testes sem banco. */
public final class InMemorySignerKeyRepository implements SignerKeyRepository {

  private final Map<Integer, StoredDataKey> dataKeys = new TreeMap<>();
  private final Map<UUID, StoredSignerKey> signerKeys = new ConcurrentHashMap<>();

  @Override
  public synchronized Optional<StoredDataKey> activeDataKey() {
    return dataKeys.values().stream().reduce((first, second) -> second);
  }

  @Override
  public synchronized Optional<StoredDataKey> dataKey(int version) {
    return Optional.ofNullable(dataKeys.get(version));
  }

  @Override
  public synchronized void insertDataKeyIfAbsent(int version, byte[] wrapped, Instant createdAt) {
    dataKeys.putIfAbsent(version, new StoredDataKey(version, wrapped.clone()));
  }

  @Override
  public void insertSignerKey(StoredSignerKey key, Instant createdAt) {
    if (signerKeys.putIfAbsent(key.keyRef(), key) != null) {
      throw new IllegalStateException("duplicate key_ref");
    }
  }

  @Override
  public Optional<StoredSignerKey> signerKey(UUID keyRef) {
    return Optional.ofNullable(signerKeys.get(keyRef));
  }

  /** Troca a linha, como um atacante com DELETE e INSERT no keystore. */
  public void replace(StoredSignerKey row) {
    signerKeys.put(row.keyRef(), row);
  }

  public void delete(UUID keyRef) {
    signerKeys.remove(keyRef);
  }
}
