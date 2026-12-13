package io.github.okeimind.idempotency.internal;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** SHA-256 de uma sequência de partes, cada uma precedida do tamanho, sem ambiguidade de junção. */
final class Digests {

  private Digests() {}

  static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }

  static byte[] sha256(String... parts) {
    MessageDigest digest = sha256();
    for (String part : parts) {
      update(digest, part.getBytes(StandardCharsets.UTF_8));
    }
    return digest.digest();
  }

  /** Acrescenta o tamanho, em 4 bytes, e os bytes. */
  static void update(MessageDigest digest, byte[] bytes) {
    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
    digest.update(bytes);
  }

  static void update(MessageDigest digest, String text) {
    update(digest, text.getBytes(StandardCharsets.UTF_8));
  }
}
