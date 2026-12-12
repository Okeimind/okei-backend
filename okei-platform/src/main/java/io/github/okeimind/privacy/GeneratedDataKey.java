package io.github.okeimind.privacy;

import java.util.Arrays;

/**
 * KEK de dados recém-gerada pelo KMS: os 32 bytes em claro e a forma embrulhada. {@link
 * #toString()} não mostra bytes e {@link #destroy()} zera a forma em claro.
 */
public final class GeneratedDataKey {

  private final byte[] plaintext;
  private final byte[] wrapped;

  public GeneratedDataKey(byte[] plaintext, byte[] wrapped) {
    this.plaintext = plaintext.clone();
    this.wrapped = wrapped.clone();
  }

  /** Cópia da KEK em claro; quem recebe zera o array depois do uso. */
  public byte[] plaintext() {
    return plaintext.clone();
  }

  public byte[] wrapped() {
    return wrapped.clone();
  }

  /** Zera a KEK em claro guardada neste objeto. */
  public void destroy() {
    Arrays.fill(plaintext, (byte) 0);
  }

  @Override
  public String toString() {
    return "GeneratedDataKey[redacted]";
  }
}
