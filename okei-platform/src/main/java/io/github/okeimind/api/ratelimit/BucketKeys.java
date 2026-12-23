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
 * classe do balde, o ambiente, a credencial e a política. O identificador da credencial nunca vai
 * em claro para a tabela. A política entra na chave para que uma política nova comece num balde
 * novo. O {@link #toString()} não mostra a chave.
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
        "credential\n"
            + identity.environment()
            + "\n"
            + identity.credentialId()
            + "\n"
            + policy.perMinute()
            + "/"
            + policy.burst());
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
