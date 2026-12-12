package io.github.okeimind.iam;

/**
 * SHA-256 do segredo da chave de API, com 32 bytes. É o que o banco guarda na coluna {@code
 * secret_sha256}.
 *
 * <p>O {@link #toString()} não mostra os bytes. A classe não redefine {@code equals}: comparar hash
 * é trabalho do comparador de tempo constante.
 */
public final class SecretHash {

  /** Tamanho do SHA-256 em bytes. */
  public static final int LENGTH = 32;

  private final byte[] bytes;

  private SecretHash(byte[] bytes) {
    this.bytes = bytes;
  }

  /** Cria o hash a partir de 32 bytes, copiados. */
  public static SecretHash of(byte[] bytes) {
    if (bytes == null || bytes.length != LENGTH) {
      throw new IllegalArgumentException("secret hash must have 32 bytes");
    }
    return new SecretHash(bytes.clone());
  }

  /** Cópia dos 32 bytes. */
  public byte[] bytes() {
    return bytes.clone();
  }

  @Override
  public String toString() {
    return "SecretHash[redacted]";
  }
}
