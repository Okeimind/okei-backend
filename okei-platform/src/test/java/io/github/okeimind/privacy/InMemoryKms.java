package io.github.okeimind.privacy;

import io.github.okeimind.privacy.internal.keys.Aead;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.SecretKey;

/**
 * Duplo de teste da {@link KmsPort}: a chave mestra nasce em código na construção e fica só em
 * memória. Conta as idas ao KMS para os testes de cache. Não é adaptador local: serve aos testes
 * dos perfis {@code api}, {@code worker} e {@code seal} fora do modo local.
 */
public final class InMemoryKms implements KmsPort {

  private final SecretKey masterKey;
  private final AtomicLong unwraps = new AtomicLong();

  public InMemoryKms() {
    byte[] raw = TestMasterKeys.randomBytes(32);
    this.masterKey = Aead.key(raw);
    Arrays.fill(raw, (byte) 0);
  }

  @Override
  public GeneratedDataKey generateDataKey(byte[] context) {
    byte[] plaintext = TestMasterKeys.randomBytes(32);
    return new GeneratedDataKey(plaintext, Aead.encrypt(masterKey, plaintext, context));
  }

  @Override
  public byte[] unwrapDataKey(byte[] wrappedDataKey, byte[] context) {
    unwraps.incrementAndGet();
    try {
      return Aead.decrypt(masterKey, wrappedDataKey, context);
    } catch (Aead.AeadFailureException e) {
      throw new KmsException("data key unwrap failed");
    }
  }

  public long unwraps() {
    return unwraps.get();
  }

  @Override
  public String toString() {
    return "InMemoryKms[redacted]";
  }
}
