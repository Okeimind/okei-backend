package io.github.okeimind.privacy.internal.keys;

import io.github.okeimind.privacy.KeyEnvironment;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** AAD do embrulho da chave do signatário e contexto do embrulho da KEK de dados. */
public final class KeyWrapping {

  /** Tamanho da AAD da chave do signatário: dois UUIDs e o byte do ambiente. */
  public static final int SIGNER_KEY_AAD_BYTES = 33;

  private KeyWrapping() {}

  /**
   * AAD {@code key_ref || account_id || ambiente}: os 16 bytes de cada UUID, na ordem do UUID, e o
   * byte fixo do ambiente, sem separador, porque os três têm tamanho fixo.
   */
  public static byte[] signerKeyAad(UUID keyRef, UUID accountId, KeyEnvironment environment) {
    return ByteBuffer.allocate(SIGNER_KEY_AAD_BYTES)
        .putLong(keyRef.getMostSignificantBits())
        .putLong(keyRef.getLeastSignificantBits())
        .putLong(accountId.getMostSignificantBits())
        .putLong(accountId.getLeastSignificantBits())
        .put(environment.code())
        .array();
  }

  /** Contexto da KEK de dados no KMS, ligado à versão: {@code okei-kek-v<versão>} em ASCII. */
  public static byte[] dataKeyContext(int version) {
    if (version < 1) {
      throw new IllegalArgumentException("data key version starts at 1");
    }
    return ("okei-kek-v" + version).getBytes(StandardCharsets.US_ASCII);
  }
}
