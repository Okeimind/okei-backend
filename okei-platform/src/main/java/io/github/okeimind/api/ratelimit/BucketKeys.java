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
 * classe do balde, quem é limitado (a credencial e o ambiente dela, ou o endereço) e a política.
 * Nem o identificador da credencial nem o endereço vão em claro para a tabela. A política entra na
 * chave para que uma política nova comece num balde novo. O {@link #toString()} não mostra a chave.
 */
final class BucketKeys {

  private static final String ALGORITHM = "HmacSHA256";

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
