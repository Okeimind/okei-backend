package io.github.okeimind.privacy.internal.keys;

import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.Tombstone;
import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Linhas de {@code kek} e {@code signer_key} no keystore separado, pelo papel de runtime. */
public interface SignerKeyRepository {

  /** KEK de dados embrulhada pelo KMS. */
  record StoredDataKey(int version, byte[] wrapped) {}

  /** Linha de {@code signer_key}, sem dado pessoal. */
  record StoredSignerKey(
      UUID keyRef, UUID accountId, KeyEnvironment environment, byte[] wrapped, int kekVersion) {}

  /** KEK de dados ativa: a de maior versão sem {@code retired_at}. */
  Optional<StoredDataKey> activeDataKey();

  Optional<StoredDataKey> dataKey(int version);

  /** Grava a KEK de dados se a versão ainda não existe; outra instância pode ter gravado antes. */
  void insertDataKeyIfAbsent(int version, byte[] wrapped, Instant createdAt);

  void insertSignerKey(StoredSignerKey key, Instant createdAt);

  Optional<StoredSignerKey> signerKey(UUID keyRef);

  /**
   * Passo 3 da destruição, numa transação do keystore: a lápide no {@code tombstone_log} (a
   * primeira fica) e a linha de {@code signer_key} fora, pela função {@code destroy_signer_key}.
   * {@code beforeCommit} roda depois da função e antes do {@code COMMIT}; se lançar, os dois
   * desfazem juntos.
   *
   * @return true quando a linha da chave existia e saiu agora
   */
  boolean destroy(Tombstone tombstone, Runnable beforeCommit);

  /**
   * O mesmo passo 3 para várias lápides, numa transação só.
   *
   * @return os {@code key_ref} cuja linha existia e saiu agora
   */
  Set<UUID> destroyAll(Collection<Tombstone> tombstones);

  /**
   * Lápides do {@code tombstone_log}, por {@code key_ref}, lidas em páginas. A lápide gravada antes
   * da chamada sempre aparece, porque o registro só cresce; a gravada durante ela pode faltar.
   */
  Map<UUID, Tombstone> tombstoneLog();

  /** Dos {@code key_ref} pedidos, os que têm linha em {@code signer_key}, com o ambiente. */
  Map<UUID, KeyEnvironment> presentKeys(Collection<UUID> keyRefs);
}
