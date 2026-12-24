package io.github.okeimind.api.ratelimit;

import io.github.okeimind.iam.CredentialIdentity;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Chave de cada balde: HMAC-SHA256, com a chave de {@code okei.api.rate-limit.bucket-key}, sobre a
 * classe do balde, quem é limitado (a credencial e o ambiente dela, o endereço ou o {@code key_id}
 * apresentado) e a política. Nenhum deles vai em claro para a tabela. A política entra na chave
 * para que uma política nova comece num balde novo. O {@link #toString()} não mostra a chave.
 */
final class BucketKeys {

  private static final String ALGORITHM = "HmacSHA256";

  /** Bytes da classe no começo da chave das linhas que são contadas. */
  static final int CLASS_PREFIX_BYTES = 4;

  private final SecretKeySpec key;

  BucketKeys(byte[] key) {
    this.key = new SecretKeySpec(Arrays.copyOf(key, key.length), ALGORITHM);
  }

  /** Chave do balde da credencial, separada por ambiente e por política. */
  byte[] credential(CredentialIdentity identity, RateLimitPolicy policy) {
    return digest(
        BucketClass.CREDENTIAL.label()
            + "\n"
            + identity.environment()
            + "\n"
            + identity.credentialId()
            + "\n"
            + text(policy));
  }

  /**
   * Chave do balde de um endereço numa classe. O endereço só entra no HMAC: os IPv4 são poucos, e
   * um resumo sem chave se inverte por varredura.
   */
  byte[] address(BucketClass bucketClass, ClientAddress address, BucketPolicy policy) {
    return digest(bucketClass.label() + "\n" + address.bucketText() + "\n" + text(policy));
  }

  /**
   * Chave do balde de um {@code key_id} apresentado. Os primeiros {@value #CLASS_PREFIX_BYTES}
   * bytes são os da classe, para as linhas dela ficarem juntas na chave primária e poderem ser
   * contadas; os outros vêm do resumo do {@code key_id}.
   */
  byte[] keyId(String keyId, BucketPolicy policy) {
    byte[] prefix = classPrefix(BucketClass.AUTH_FAILURE_KEY_ID);
    byte[] digest =
        digest(BucketClass.AUTH_FAILURE_KEY_ID.label() + "\n" + keyId + "\n" + text(policy));
    System.arraycopy(prefix, 0, digest, 0, prefix.length);
    return digest;
  }

  /** O começo da chave de toda linha da classe. */
  byte[] classPrefix(BucketClass bucketClass) {
    return Arrays.copyOf(digest("prefix\n" + bucketClass.label()), CLASS_PREFIX_BYTES);
  }

  /** Chave do balde de transbordo da classe na tabela, fora da faixa das linhas dela. */
  byte[] overflow(BucketClass bucketClass, BucketPolicy policy) {
    return digest("overflow\n" + bucketClass.label() + "\n" + text(policy));
  }

  private static String text(BucketPolicy policy) {
    return policy.perMinute() + "/" + policy.burst();
  }

  private byte[] digest(String input) {
    try {
      Mac mac = Mac.getInstance(ALGORITHM);
      mac.init(key);
      return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException | InvalidKeyException error) {
      throw new IllegalStateException("HMAC-SHA256 unavailable", error);
    }
  }

  @Override
  public String toString() {
    return "BucketKeys[redacted]";
  }
}
