package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Certificado de selo de teste com o pacote do PFX montado para um ambiente. */
record SealMaterial(
    TestCa.Issued issued, byte[] pkcs12, char[] password, TestKms kms, byte[] content) {

  static SealMaterial of(SealEnvironment environment, TestCa.Issued issued) {
    char[] password = TestCa.newPassword();
    byte[] pkcs12 = issued.pkcs12(password);
    TestKms kms = new TestKms();
    return new SealMaterial(
        issued,
        pkcs12,
        password,
        kms,
        PfxPackage.assemble(environment, issued.serial(), pkcs12, password, kms));
  }

  X509Certificate certificate() {
    return issued.certificate();
  }

  /**
   * KMS em memória que conta as chamadas e pode falhar. Não confere o contexto: assim, num pacote
   * de outro ambiente ou serial, quem recusa é só a AAD do pacote.
   */
  static final class TestKms implements PfxKeyPort, DataKeyWrapper {

    private final SecretKeySpec master;
    private volatile boolean failing;
    volatile int unwraps;
    volatile byte[] clearDataKey;
    volatile byte[] lastUnwrapped;
    volatile byte[] lastContext;

    TestKms() {
      byte[] key = new byte[32];
      new SecureRandom().nextBytes(key);
      master = new SecretKeySpec(key, "AES");
    }

    void fail(boolean value) {
      failing = value;
    }

    @Override
    public byte[] wrapDataKey(byte[] dataKey, byte[] context) {
      clearDataKey = dataKey.clone();
      byte[] nonce = new byte[12];
      new SecureRandom().nextBytes(nonce);
      byte[] sealed = run(Cipher.ENCRYPT_MODE, nonce, dataKey);
      byte[] wrapped = Arrays.copyOf(nonce, 12 + sealed.length);
      System.arraycopy(sealed, 0, wrapped, 12, sealed.length);
      return wrapped;
    }

    @Override
    public byte[] unwrapDataKey(byte[] wrapped, byte[] context) {
      unwraps++;
      if (failing) {
        throw new PfxKeyException();
      }
      lastContext = context;
      lastUnwrapped =
          run(
              Cipher.DECRYPT_MODE,
              Arrays.copyOf(wrapped, 12),
              Arrays.copyOfRange(wrapped, 12, wrapped.length));
      return lastUnwrapped;
    }

    private byte[] run(int mode, byte[] nonce, byte[] input) {
      try {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, master, new GCMParameterSpec(128, nonce));
        return cipher.doFinal(input);
      } catch (GeneralSecurityException e) {
        throw new PfxKeyException();
      }
    }
  }
}
