package io.github.okeimind.privacy;

import io.github.okeimind.privacy.internal.keys.Hkdf;
import java.util.Arrays;

/**
 * Subchaves derivadas da chave do signatário por HKDF-SHA256 (RFC 5869), sem sal, com o rótulo como
 * {@code info} e 32 bytes de saída:
 *
 * <ul>
 *   <li>{@value #TRAIL_HMAC_LABEL}: HMAC dos campos pessoais da trilha;
 *   <li>{@value #FIELD_ENCRYPTION_LABEL}: cifra de campo no banco principal;
 *   <li>{@value #IMAGE_ENCRYPTION_LABEL}: cifra das imagens de evidência.
 * </ul>
 *
 * <p>Os getters devolvem cópias. {@link #toString()} não mostra bytes e {@link #destroy()} zera as
 * três.
 */
public final class SignerSubkeys {

  public static final String TRAIL_HMAC_LABEL = "trail-hmac-v1";
  public static final String FIELD_ENCRYPTION_LABEL = "field-enc-v1";
  public static final String IMAGE_ENCRYPTION_LABEL = "image-enc-v1";

  private final byte[] trailHmac;
  private final byte[] fieldEncryption;
  private final byte[] imageEncryption;

  private SignerSubkeys(byte[] trailHmac, byte[] fieldEncryption, byte[] imageEncryption) {
    this.trailHmac = trailHmac;
    this.fieldEncryption = fieldEncryption;
    this.imageEncryption = imageEncryption;
  }

  /** Deriva as três subchaves de uma chave de 32 bytes. Não guarda a chave. */
  public static SignerSubkeys derive(byte[] signerKey) {
    if (signerKey.length != 32) {
      throw new IllegalArgumentException("signer key must have 32 bytes");
    }
    return new SignerSubkeys(
        Hkdf.subkey(signerKey, TRAIL_HMAC_LABEL),
        Hkdf.subkey(signerKey, FIELD_ENCRYPTION_LABEL),
        Hkdf.subkey(signerKey, IMAGE_ENCRYPTION_LABEL));
  }

  public byte[] trailHmac() {
    return trailHmac.clone();
  }

  public byte[] fieldEncryption() {
    return fieldEncryption.clone();
  }

  public byte[] imageEncryption() {
    return imageEncryption.clone();
  }

  /** Zera as três subchaves guardadas neste objeto. */
  public void destroy() {
    Arrays.fill(trailHmac, (byte) 0);
    Arrays.fill(fieldEncryption, (byte) 0);
    Arrays.fill(imageEncryption, (byte) 0);
  }

  @Override
  public String toString() {
    return "SignerSubkeys[redacted]";
  }
}
