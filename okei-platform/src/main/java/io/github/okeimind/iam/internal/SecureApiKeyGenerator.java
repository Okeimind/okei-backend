package io.github.okeimind.iam.internal;

import io.github.okeimind.iam.ApiKey;
import io.github.okeimind.iam.ApiKeys;
import io.github.okeimind.iam.GeneratedApiKey;
import io.github.okeimind.iam.SecretHash;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Gera a chave de API com {@link SecureRandom}: {@code key_id} de 16 bytes em hexadecimal minúsculo
 * (32 caracteres) e segredo de 32 bytes em base64url sem preenchimento (43 caracteres). O hash é o
 * SHA-256 dos 43 caracteres do segredo em ASCII.
 *
 * <p>Nenhum contador, relógio ou UUIDv7 entra no {@code key_id}. A classe não escreve em log e
 * apaga do array os bytes do segredo depois de codificá-los.
 */
public final class SecureApiKeyGenerator implements ApiKeys {

  static final String PRODUCTION = "production";
  static final String SANDBOX = "sandbox";
  static final String PRODUCTION_PREFIX = "ak_live_";
  static final String SANDBOX_PREFIX = "ak_test_";
  static final char SEPARATOR = '.';
  static final int KEY_ID_BYTES = 16;
  static final int SECRET_BYTES = 32;

  private static final HexFormat HEX = HexFormat.of();
  private static final Base64.Encoder BASE64URL = Base64.getUrlEncoder().withoutPadding();

  private final SecureRandom random;

  public SecureApiKeyGenerator() {
    this(new SecureRandom());
  }

  /** O tipo do parâmetro só aceita gerador criptográfico. */
  SecureApiKeyGenerator(SecureRandom random) {
    this.random = random;
  }

  @Override
  public GeneratedApiKey generate(String environment) {
    String prefix = prefixOf(environment);

    byte[] keyIdBytes = new byte[KEY_ID_BYTES];
    random.nextBytes(keyIdBytes);
    String keyId = HEX.formatHex(keyIdBytes);

    byte[] secretBytes = new byte[SECRET_BYTES];
    random.nextBytes(secretBytes);
    String secret = BASE64URL.encodeToString(secretBytes);
    Arrays.fill(secretBytes, (byte) 0);

    SecretHash hash = SecretHash.of(sha256(secret.getBytes(StandardCharsets.US_ASCII)));
    ApiKey key = ApiKey.of(prefix + keyId + SEPARATOR + secret);
    return new GeneratedApiKey(environment, keyId, key, hash);
  }

  /** Prefixo da chave no ambiente; recusa ambiente fora de {@code production} e {@code sandbox}. */
  static String prefixOf(String environment) {
    if (PRODUCTION.equals(environment)) {
      return PRODUCTION_PREFIX;
    }
    if (SANDBOX.equals(environment)) {
      return SANDBOX_PREFIX;
    }
    throw new IllegalArgumentException("environment must be production or sandbox");
  }

  static byte[] sha256(byte[] input) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(input);
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException("SHA-256 is not available", error);
    }
  }
}
