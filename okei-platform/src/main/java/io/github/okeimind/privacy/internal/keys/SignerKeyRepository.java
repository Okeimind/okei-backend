package io.github.okeimind.privacy.internal.keys;

import io.github.okeimind.privacy.KeyEnvironment;
import java.time.Instant;
import java.util.Optional;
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
}
