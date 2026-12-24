package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Pacote do PFX: o PKCS#12 do certificado de selo e a senha dele, cifrados juntos. O formato tem
 * este dono só, com a montagem e a leitura.
 *
 * <pre>
 * versão (1) | tamanho da chave embrulhada (2) | chave embrulhada | nonce (12) | cifrado | tag (16)
 * </pre>
 *
 * <p>O cifrado é AES-256-GCM sobre {@code tamanho do PKCS#12 (4) | PKCS#12 | senha em UTF-8}, com
 * uma chave de dados nova por pacote, embrulhada pela KEK do PFX. A AAD é o ambiente e o serial do
 * certificado ({@code production:0a1b}), que não estão no pacote: quem abre diz qual espera.
 *
 * <p>A leitura zera a chave de dados, o PKCS#12 e a senha antes de voltar, também na falha. As
 * cópias que a JCA faz por dentro (a chave expandida do AES) ficam até a coleta de lixo.
 */
public final class PfxPackage {

  static final byte VERSION = 1;
  static final int NONCE_LENGTH = 12;
  static final int TAG_LENGTH = 16;

  /** Maior pacote aceito; um PKCS#12 com a cadeia fica bem abaixo. */
  static final int MAX_LENGTH = 1 << 20;

  private static final int HEADER_LENGTH = 3;
  private static final SecureRandom RANDOM = new SecureRandom();

  private PfxPackage() {}

  /**
   * Monta o pacote de um PKCS#12. O serial da AAD é o do certificado que está nele. Quem chama
   * continua dono dos arrays recebidos e os zera.
   *
   * <p>Um certificado que a subida recusaria não chega a virar pacote. Aqui não se sabe qual é a
   * âncora, e a raiz autoassinada no fim da cadeia faz esse papel. A lista de âncoras do ambiente
   * só é conferida na subida.
   *
   * @param clock relógio em que a validade é vista
   * @throws IllegalArgumentException se o PKCS#12 não abre com a senha ou não serve para o selo;
   *     sem a causa e sem os valores
   */
  public static byte[] build(
      SealEnvironment environment,
      byte[] pkcs12,
      char[] password,
      DataKeyWrapper wrapper,
      Clock clock) {
    SealKey key = read(pkcs12, password);
    List<X509Certificate> chain = key.chain();
    X509Certificate last = chain.getLast();
    boolean rooted =
        chain.size() > 1 && last.getSubjectX500Principal().equals(last.getIssuerX500Principal());
    SealCertificateRequirements.unmet(
            rooted ? chain.subList(0, chain.size() - 1) : chain,
            rooted ? Optional.of(last) : Optional.empty(),
            environment == SealEnvironment.PRODUCTION,
            clock.instant())
        .ifPresent(requirement -> {
          throw new IllegalArgumentException(requirement.message());
        });
    return assemble(environment, key.certificate().serial(), pkcs12, password, wrapper);
  }

  private static SealKey read(byte[] pkcs12, char[] password) {
    try {
      return SealKey.fromPkcs12(pkcs12, 0, pkcs12.length, password);
    } catch (GeneralSecurityException e) {
      throw new IllegalArgumentException("the PKCS#12 does not hold one usable RSA seal key");
    }
  }

  /** A montagem sem a conferência do certificado, para o teste da subida. */
  static byte[] assemble(
      SealEnvironment environment,
      String serial,
      byte[] pkcs12,
      char[] password,
      DataKeyWrapper wrapper) {
    byte[] aad = additionalData(environment, serial);
    byte[] dataKeyBytes = new byte[DataKey.LENGTH];
    RANDOM.nextBytes(dataKeyBytes);
    byte[] plaintext = join(pkcs12, password);
    try (DataKey dataKey = new DataKey(dataKeyBytes)) {
      byte[] wrapped = wrapper.wrapDataKey(dataKeyBytes, aad.clone());
      if (wrapped.length < 1 || wrapped.length > 0xFFFF) {
        throw new IllegalArgumentException("the wrapped data key does not fit in the package");
      }
      byte[] nonce = new byte[NONCE_LENGTH];
      RANDOM.nextBytes(nonce);
      byte[] sealed = cipher(Cipher.ENCRYPT_MODE, dataKey, nonce, aad).doFinal(plaintext);
      return ByteBuffer.allocate(HEADER_LENGTH + wrapped.length + nonce.length + sealed.length)
          .put(VERSION)
          .putShort((short) wrapped.length)
          .put(wrapped)
          .put(nonce)
          .put(sealed)
          .array();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("PFX package encryption failed");
    } finally {
      Arrays.fill(plaintext, (byte) 0);
    }
  }

  /**
   * Abre o pacote e devolve a chave de selo.
   *
   * @param opener lê o PKCS#12 decifrado; em produção, {@link SealKey#fromPkcs12}
   * @throws StartupRefusedException em toda falha, com o motivo e sem nenhum valor
   */
  static SealKey open(
      byte[] content,
      SealEnvironment environment,
      String serial,
      PfxKeyPort keys,
      Pkcs12Opener opener) {
    if (content.length < HEADER_LENGTH || content.length > MAX_LENGTH) {
      throw new StartupRefusedException("the PFX package is truncated or too large");
    }
    ByteBuffer buffer = ByteBuffer.wrap(content);
    if (buffer.get() != VERSION) {
      throw new StartupRefusedException("unknown PFX package version");
    }
    int wrappedLength = Short.toUnsignedInt(buffer.getShort());
    int sealedLength = buffer.remaining() - wrappedLength - NONCE_LENGTH;
    if (wrappedLength == 0 || sealedLength <= TAG_LENGTH) {
      throw new StartupRefusedException("the PFX package is truncated");
    }
    byte[] wrapped = new byte[wrappedLength];
    byte[] nonce = new byte[NONCE_LENGTH];
    byte[] sealed = new byte[sealedLength];
    buffer.get(wrapped).get(nonce).get(sealed);

    byte[] aad = additionalData(environment, serial);
    byte[] plaintext = new byte[sealedLength - TAG_LENGTH];
    try (DataKey dataKey = unwrap(keys, wrapped, aad)) {
      cipher(Cipher.DECRYPT_MODE, dataKey, nonce, aad).doFinal(sealed, 0, sealedLength, plaintext);
      return split(plaintext, opener);
    } catch (StartupRefusedException e) {
      throw e;
    } catch (GeneralSecurityException | RuntimeException e) {
      // A causa pode descrever o conteúdo e não vai adiante.
      throw new StartupRefusedException(
          "the PFX package was not opened for this environment and certificate serial");
    } finally {
      Arrays.fill(plaintext, (byte) 0);
    }
  }

  private static DataKey unwrap(PfxKeyPort keys, byte[] wrapped, byte[] aad) {
    byte[] dataKey;
    try {
      dataKey = keys.unwrapDataKey(wrapped, aad.clone());
    } catch (RuntimeException e) {
      throw new StartupRefusedException("the KMS did not unwrap the PFX data key");
    }
    if (dataKey.length != DataKey.LENGTH) {
      Arrays.fill(dataKey, (byte) 0);
      throw new StartupRefusedException("the KMS returned a data key of the wrong length");
    }
    return new DataKey(dataKey);
  }

  private static SealKey split(byte[] plaintext, Pkcs12Opener opener)
      throws GeneralSecurityException {
    int pkcs12Length = plaintext.length < Integer.BYTES ? -1 : ByteBuffer.wrap(plaintext).getInt();
    if (pkcs12Length < 1 || pkcs12Length > plaintext.length - Integer.BYTES) {
      throw new GeneralSecurityException("malformed PFX package content");
    }
    int passwordOffset = Integer.BYTES + pkcs12Length;
    char[] password = decode(plaintext, passwordOffset, plaintext.length - passwordOffset);
    try {
      return opener.open(plaintext, Integer.BYTES, pkcs12Length, password);
    } finally {
      Arrays.fill(password, '\0');
    }
  }

  private static byte[] join(byte[] pkcs12, char[] password) {
    ByteBuffer encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(password));
    try {
      return ByteBuffer.allocate(Integer.BYTES + pkcs12.length + encoded.remaining())
          .putInt(pkcs12.length)
          .put(pkcs12)
          .put(encoded)
          .array();
    } finally {
      Arrays.fill(encoded.array(), (byte) 0);
    }
  }

  private static char[] decode(byte[] bytes, int offset, int length)
      throws GeneralSecurityException {
    CharBuffer decoded;
    try {
      decoded = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, offset, length));
    } catch (CharacterCodingException e) {
      throw new GeneralSecurityException("malformed PFX package content");
    }
    char[] password = new char[decoded.remaining()];
    decoded.get(password);
    Arrays.fill(decoded.array(), '\0');
    return password;
  }

  private static Cipher cipher(int mode, DataKey key, byte[] nonce, byte[] aad)
      throws GeneralSecurityException {
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(mode, key, new GCMParameterSpec(TAG_LENGTH * 8, nonce));
    cipher.updateAAD(aad);
    return cipher;
  }

  /** Ambiente e serial, com alfabetos que não contêm o separador. */
  private static byte[] additionalData(SealEnvironment environment, String serial) {
    return (environment.id() + ":" + serial).getBytes(StandardCharsets.US_ASCII);
  }

  /** Lê a chave do PKCS#12 que está num trecho do array. Não guarda nem altera os arrays. */
  @FunctionalInterface
  interface Pkcs12Opener {
    SealKey open(byte[] content, int offset, int length, char[] password)
        throws GeneralSecurityException;
  }
}
