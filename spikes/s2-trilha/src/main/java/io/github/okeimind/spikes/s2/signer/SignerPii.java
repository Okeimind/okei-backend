package io.github.okeimind.spikes.s2.signer;

import io.github.okeimind.spikes.s2.keystore.Aead;
import io.github.okeimind.spikes.s2.keystore.SignerSubkeys;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Cifra de campo e HMAC dos dados pessoais do signatário com as subchaves da chave dele.
 *
 * <p>Campo: AES-256-GCM com a subchave {@code field-enc-v1} e AAD {@code id do signatário || nome
 * da coluna}. HMAC: HMAC-SHA256 com a subchave {@code trail-hmac-v1} sobre o texto em UTF-8, em
 * hexadecimal minúsculo.
 */
public final class SignerPii {

  private SignerPii() {}

  public static byte[] encryptField(
      SignerSubkeys subkeys, UUID signerId, String column, String value) {
    return Aead.encrypt(
        Aead.key(subkeys.fieldEnc()),
        value.getBytes(StandardCharsets.UTF_8),
        fieldAad(signerId, column));
  }

  public static String decryptField(
      SignerSubkeys subkeys, UUID signerId, String column, byte[] sealed) {
    return new String(
        Aead.decrypt(Aead.key(subkeys.fieldEnc()), sealed, fieldAad(signerId, column)),
        StandardCharsets.UTF_8);
  }

  public static String hmacHex(byte[] trailHmacKey, String value) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(trailHmacKey, "HmacSHA256"));
      return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("HmacSHA256 unavailable", e);
    }
  }

  private static byte[] fieldAad(UUID signerId, String column) {
    byte[] name = column.getBytes(StandardCharsets.US_ASCII);
    return ByteBuffer.allocate(16 + name.length)
        .putLong(signerId.getMostSignificantBits())
        .putLong(signerId.getLeastSignificantBits())
        .put(name)
        .array();
  }
}
