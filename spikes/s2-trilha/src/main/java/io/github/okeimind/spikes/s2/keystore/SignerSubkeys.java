package io.github.okeimind.spikes.s2.keystore;

import java.nio.charset.StandardCharsets;

/**
 * Subchaves derivadas da chave do signatário por HKDF-SHA256, sem sal, com um rótulo por uso.
 *
 * <ul>
 *   <li>{@code trail-hmac-v1}: HMAC dos campos pessoais da trilha;
 *   <li>{@code field-enc-v1}: cifra de campo no banco principal;
 *   <li>{@code image-enc-v1}: cifra das imagens de evidência.
 * </ul>
 *
 * <p>{@link #toString()} não mostra bytes.
 */
public final class SignerSubkeys {

  public static final String TRAIL_HMAC_LABEL = "trail-hmac-v1";
  public static final String FIELD_ENC_LABEL = "field-enc-v1";
  public static final String IMAGE_ENC_LABEL = "image-enc-v1";

  private final byte[] trailHmac;
  private final byte[] fieldEnc;
  private final byte[] imageEnc;

  private SignerSubkeys(byte[] trailHmac, byte[] fieldEnc, byte[] imageEnc) {
    this.trailHmac = trailHmac;
    this.fieldEnc = fieldEnc;
    this.imageEnc = imageEnc;
  }

  public static SignerSubkeys derive(byte[] signerKey) {
    if (signerKey.length != Aead.KEY_BYTES) {
      throw new IllegalArgumentException("signer key must have 32 bytes");
    }
    return new SignerSubkeys(
        subkey(signerKey, TRAIL_HMAC_LABEL),
        subkey(signerKey, FIELD_ENC_LABEL),
        subkey(signerKey, IMAGE_ENC_LABEL));
  }

  static byte[] subkey(byte[] signerKey, String label) {
    return Hkdf.derive(
        signerKey, new byte[0], label.getBytes(StandardCharsets.US_ASCII), Aead.KEY_BYTES);
  }

  public byte[] trailHmac() {
    return trailHmac.clone();
  }

  public byte[] fieldEnc() {
    return fieldEnc.clone();
  }

  public byte[] imageEnc() {
    return imageEnc.clone();
  }

  @Override
  public String toString() {
    return "SignerSubkeys[redacted]";
  }
}
