package io.github.okeimind.spikes.s2.keystore;

import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

/**
 * "KMS" do spike: uma chave mestra AES-256 gerada na construção, só em memória, que embrulha e
 * desembrulha as KEKs de dados com AES-256-GCM.
 *
 * <p>A chave mestra não sai do objeto: não há método que a devolva, ela não é gravada nem impressa,
 * e cada execução gera outra. Representa a chave não exportável de um KMS gerenciado.
 */
public final class InMemoryKms {

  private final SecretKey masterKey;
  private final AtomicLong decryptCalls = new AtomicLong();

  public InMemoryKms() {
    try {
      KeyGenerator generator = KeyGenerator.getInstance("AES");
      generator.init(256, new SecureRandom());
      this.masterKey = generator.generateKey();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("AES unavailable", e);
    }
  }

  /** KEK de dados nova: 32 bytes aleatórios e a forma embrulhada pela chave mestra. */
  public DataKey generateDataKey(int kekVersion) {
    byte[] plaintext = new byte[Aead.KEY_BYTES];
    new SecureRandom().nextBytes(plaintext);
    return new DataKey(plaintext, Aead.encrypt(masterKey, plaintext, context(kekVersion)));
  }

  /** Desembrulha uma KEK de dados. Cada chamada conta como uma ida ao KMS. */
  public byte[] decryptDataKey(int kekVersion, byte[] wrapped) {
    decryptCalls.incrementAndGet();
    return Aead.decrypt(masterKey, wrapped, context(kekVersion));
  }

  /** Quantas vezes a KEK de dados foi desembrulhada pelo KMS. */
  public long decryptCalls() {
    return decryptCalls.get();
  }

  private static byte[] context(int kekVersion) {
    return ("okei-s2-kek-v" + kekVersion).getBytes(StandardCharsets.US_ASCII);
  }

  @Override
  public String toString() {
    return "InMemoryKms[redacted]";
  }

  /** KEK de dados em claro e embrulhada. {@link #toString()} não mostra bytes. */
  public static final class DataKey {
    private final byte[] plaintext;
    private final byte[] wrapped;

    DataKey(byte[] plaintext, byte[] wrapped) {
      this.plaintext = plaintext;
      this.wrapped = wrapped;
    }

    public byte[] plaintext() {
      return plaintext.clone();
    }

    public byte[] wrapped() {
      return wrapped.clone();
    }

    @Override
    public String toString() {
      return "DataKey[redacted]";
    }
  }
}
