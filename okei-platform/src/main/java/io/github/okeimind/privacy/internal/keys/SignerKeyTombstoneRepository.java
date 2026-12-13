package io.github.okeimind.privacy.internal.keys;

import io.github.okeimind.privacy.Tombstone;
import java.util.Map;
import java.util.UUID;

/** Lápides de {@code signer_key_tombstone} no banco principal, pelo papel {@code app_worker}. */
public interface SignerKeyTombstoneRepository {

  /**
   * Insere a lápide com {@code ON CONFLICT (key_ref) DO NOTHING}, na transação do principal que
   * estiver aberta.
   *
   * @return true quando a linha foi inserida agora
   */
  boolean insertIfAbsent(Tombstone tombstone);

  /** Todas as lápides, por {@code key_ref}. */
  Map<UUID, Tombstone> all();
}
