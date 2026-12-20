package io.github.okeimind.privacy.crypto;

import io.github.okeimind.privacy.KeyService;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * HMAC dos campos pessoais da trilha: HMAC-SHA256 com a subchave {@code trail-hmac-v1} do
 * signatário, sobre os bytes UTF-8 do valor, em hexadecimal minúsculo de {@value #HEX_LENGTH}
 * caracteres.
 *
 * <p>O serviço não normaliza: maiúscula, espaço e acento mudam o HMAC. Texto com surrogate sem par
 * é recusado ({@link CryptoInputRejectedException}), para dois valores diferentes nunca darem os
 * mesmos bytes. A normalização de cada campo (e-mail, telefone, data) é de quem chama. A comparação
 * com um HMAC recebido é em tempo constante, por {@link MessageDigest#isEqual}.
 */
public final class TrailHmac {

  public static final int HEX_LENGTH = 64;

  /** Comparação de bytes; a de produção é {@link MessageDigest#isEqual}. */
  @FunctionalInterface
  interface Comparison {
    boolean equal(byte[] expected, byte[] received);
  }

  static final Comparison CONSTANT_TIME = MessageDigest::isEqual;

  private static final HexFormat HEX = HexFormat.of();

  private final SubkeyLease subkeys;
  private final Comparison comparison;

  public TrailHmac(KeyService keys) {
    this(new SubkeyLease(keys, SubkeyLease.Observer.NONE), CONSTANT_TIME);
  }

  TrailHmac(SubkeyLease subkeys, Comparison comparison) {
    this.subkeys = subkeys;
    this.comparison = comparison;
  }

  /**
   * HMAC do valor com a subchave da trilha do signatário.
   *
   * @throws CryptoInputRejectedException com surrogate sem par
   * @throws SignerKeyUnavailableException se a chave foi destruída ou não desembrulha
   */
  public String hmac(UUID keyRef, String value) {
    Objects.requireNonNull(keyRef, "keyRef");
    Objects.requireNonNull(value, "value");
    return HEX.formatHex(compute(keyRef, value));
  }

  /**
   * Confere um HMAC recebido contra o recalculado, em tempo constante. Recebido fora do formato (64
   * caracteres {@code [0-9a-f]}) não confere.
   *
   * @throws SignerKeyUnavailableException se a chave foi destruída ou não desembrulha
   */
  public boolean matches(UUID keyRef, String value, String received) {
    Objects.requireNonNull(keyRef, "keyRef");
    Objects.requireNonNull(value, "value");
    Objects.requireNonNull(received, "received");
    byte[] expected = compute(keyRef, value);
    byte[] parsed = parse(received);
    if (parsed == null) {
      return false;
    }
    return comparison.equal(expected, parsed);
  }

  private byte[] compute(UUID keyRef, String value) {
    byte[] data = StrictUtf8.encode(value);
    try {
      return subkeys.use(keyRef, Purpose.TRAIL_HMAC, subkey -> hmacSha256(subkey, data));
    } finally {
      Arrays.fill(data, (byte) 0);
    }
  }

  /** HMAC-SHA256 do JCE, com um {@link Mac} por chamada. */
  static byte[] hmacSha256(byte[] key, byte[] data) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return mac.doFinal(data);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("HmacSHA256 unavailable");
    }
  }

  private static byte @org.jspecify.annotations.Nullable [] parse(String received) {
    if (received.length() != HEX_LENGTH) {
      return null;
    }
    for (int i = 0; i < HEX_LENGTH; i++) {
      char c = received.charAt(i);
      if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
        return null;
      }
    }
    return HEX.parseHex(received);
  }
}
