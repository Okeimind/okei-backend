package io.github.okeimind.spikes.s2.keystore;

import java.io.ByteArrayOutputStream;
import java.security.GeneralSecurityException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** HKDF com HMAC-SHA256 (RFC 5869): extração e expansão. */
public final class Hkdf {

  private static final int HASH_BYTES = 32;

  private Hkdf() {}

  /**
   * HKDF completo. Sal vazio equivale a 32 bytes zero, como diz a seção 2.2 da RFC.
   *
   * @param length bytes de saída, até 255 * 32
   */
  public static byte[] derive(byte[] inputKey, byte[] salt, byte[] info, int length) {
    return expand(extract(salt, inputKey), info, length);
  }

  static byte[] extract(byte[] salt, byte[] inputKey) {
    byte[] effectiveSalt = salt.length == 0 ? new byte[HASH_BYTES] : salt;
    return hmac(effectiveSalt, inputKey);
  }

  static byte[] expand(byte[] prk, byte[] info, int length) {
    if (length <= 0 || length > 255 * HASH_BYTES) {
      throw new IllegalArgumentException("invalid HKDF output length");
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream(length);
    byte[] previous = new byte[0];
    for (int counter = 1; out.size() < length; counter++) {
      byte[] input = new byte[previous.length + info.length + 1];
      System.arraycopy(previous, 0, input, 0, previous.length);
      System.arraycopy(info, 0, input, previous.length, info.length);
      input[input.length - 1] = (byte) counter;
      previous = hmac(prk, input);
      out.write(previous, 0, Math.min(previous.length, length - out.size()));
    }
    return out.toByteArray();
  }

  static byte[] hmac(byte[] key, byte[] data) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return mac.doFinal(data);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("HmacSHA256 unavailable", e);
    }
  }
}
