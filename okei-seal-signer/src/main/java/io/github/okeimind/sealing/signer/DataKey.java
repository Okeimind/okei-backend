package io.github.okeimind.sealing.signer;

import java.io.NotSerializableException;
import java.io.ObjectOutputStream;
import java.util.Arrays;
import javax.crypto.SecretKey;

/**
 * Chave AES-256 sobre o array recebido, sem cópia, para que {@link #close()} zere a própria chave.
 * O {@code SecretKeySpec} do JDK guarda uma cópia que não se consegue apagar.
 */
final class DataKey implements SecretKey, AutoCloseable {

  static final int LENGTH = 32;

  private static final long serialVersionUID = 1L;

  private final transient byte[] value;

  DataKey(byte[] value) {
    this.value = value;
  }

  @Override
  public String getAlgorithm() {
    return "AES";
  }

  @Override
  public String getFormat() {
    return "RAW";
  }

  /** Cópia, que o {@code Cipher} do JDK zera depois de montar a chave dele. */
  @Override
  public byte[] getEncoded() {
    return value.clone();
  }

  @Override
  public void close() {
    Arrays.fill(value, (byte) 0);
  }

  private void writeObject(ObjectOutputStream out) throws NotSerializableException {
    throw new NotSerializableException(DataKey.class.getName());
  }

  @Override
  public String toString() {
    return "DataKey[redacted]";
  }
}
