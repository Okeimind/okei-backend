package io.github.okeimind.privacy.internal.keys;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * AES-256-GCM com nonce aleatório de 12 bytes e tag de 128 bits. O resultado é {@code nonce ||
 * cifrado || tag}; para uma chave de 32 bytes, 60 bytes.
 *
 * <p>Falha de autenticação (AAD diferente, bytes alterados, chave errada) vira {@link
 * AeadFailureException}, sem o valor de entrada na mensagem e sem a causa do JCE.
 */
public final class Aead {

  public static final int KEY_BYTES = 32;
  public static final int NONCE_BYTES = 12;
  public static final int TAG_BYTES = 16;

  private static final SecureRandom RANDOM = new SecureRandom();

  private Aead() {}

  /** Chave AES-256 a partir de 32 bytes. A {@link SecretKeySpec} guarda uma cópia. */
  public static SecretKey key(byte[] raw) {
    if (raw.length != KEY_BYTES) {
      throw new IllegalArgumentException("AES-256 key must have 32 bytes");
    }
    return new SecretKeySpec(raw, "AES");
  }

  public static byte[] encrypt(SecretKey key, byte[] plaintext, byte[] aad) {
    byte[] nonce = new byte[NONCE_BYTES];
    RANDOM.nextBytes(nonce);
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BYTES * 8, nonce));
      cipher.updateAAD(aad);
      byte[] sealed = cipher.doFinal(plaintext);
      return ByteBuffer.allocate(NONCE_BYTES + sealed.length).put(nonce).put(sealed).array();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("AES-GCM encryption failed");
    }
  }

  public static byte[] decrypt(SecretKey key, byte[] sealed, byte[] aad) {
    if (sealed.length < NONCE_BYTES + TAG_BYTES) {
      throw new AeadFailureException();
    }
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(
          Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BYTES * 8, sealed, 0, NONCE_BYTES));
      cipher.updateAAD(aad);
      return cipher.doFinal(sealed, NONCE_BYTES, sealed.length - NONCE_BYTES);
    } catch (GeneralSecurityException e) {
      throw new AeadFailureException();
    }
  }

  /** Falha de autenticação ou de formato ao decifrar. */
  public static final class AeadFailureException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    AeadFailureException() {
      super("AES-GCM authentication failed");
    }
  }
}
