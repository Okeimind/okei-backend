package io.github.okeimind.privacy.crypto;

import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Texto cifrado v1: {@code 0x01 || nonce (12) || cifrado || tag (16)}, AES-256-GCM com nonce de
 * {@link SecureRandom} por operação e tag de 128 bits. Cada operação cria o próprio {@link Cipher}:
 * a instância não é segura entre threads.
 */
final class CiphertextV1 {

  static final byte VERSION = Aad.VERSION_1;
  static final int NONCE_BYTES = 12;
  static final int TAG_BYTES = 16;
  static final int HEADER_BYTES = 1 + NONCE_BYTES;

  /** Bytes que o formato acrescenta ao texto claro. */
  static final int OVERHEAD = HEADER_BYTES + TAG_BYTES;

  private static final String TRANSFORMATION = "AES/GCM/NoPadding";
  private static final SecureRandom RANDOM = new SecureRandom();

  private CiphertextV1() {}

  static byte[] seal(byte[] key, byte[] aad, byte[] plaintext) {
    byte[] nonce = new byte[NONCE_BYTES];
    RANDOM.nextBytes(nonce);
    byte[] sealed = new byte[OVERHEAD + plaintext.length];
    sealed[0] = VERSION;
    System.arraycopy(nonce, 0, sealed, 1, NONCE_BYTES);
    try {
      Cipher cipher = Cipher.getInstance(TRANSFORMATION);
      cipher.init(
          Cipher.ENCRYPT_MODE,
          new SecretKeySpec(key, "AES"),
          new GCMParameterSpec(TAG_BYTES * 8, nonce));
      cipher.updateAAD(aad);
      int written = cipher.doFinal(plaintext, 0, plaintext.length, sealed, HEADER_BYTES);
      if (written != plaintext.length + TAG_BYTES) {
        throw new IllegalStateException("AES-GCM produced an unexpected length");
      }
      return sealed;
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("AES-GCM encryption failed");
    }
  }

  /**
   * Confere a estrutura antes de buscar a chave: vazio ou curto demais sai como falha de
   * autenticação; versão diferente de {@code 0x01}, como falha de formato.
   */
  static void checkStructure(byte[] sealed) {
    if (sealed.length == 0) {
      throw new CiphertextAuthenticationException();
    }
    if (sealed[0] != VERSION) {
      throw new CiphertextFormatException();
    }
    if (sealed.length < OVERHEAD) {
      throw new CiphertextAuthenticationException();
    }
  }

  static byte[] open(byte[] key, byte[] aad, byte[] sealed) {
    checkStructure(sealed);
    try {
      Cipher cipher = Cipher.getInstance(TRANSFORMATION);
      cipher.init(
          Cipher.DECRYPT_MODE,
          new SecretKeySpec(key, "AES"),
          new GCMParameterSpec(TAG_BYTES * 8, sealed, 1, NONCE_BYTES));
      cipher.updateAAD(aad);
      return cipher.doFinal(sealed, HEADER_BYTES, sealed.length - HEADER_BYTES);
    } catch (GeneralSecurityException e) {
      throw new CiphertextAuthenticationException();
    }
  }
}
