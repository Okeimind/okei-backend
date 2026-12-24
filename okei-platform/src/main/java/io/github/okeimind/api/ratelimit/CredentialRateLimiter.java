package io.github.okeimind.api.ratelimit;

import io.github.okeimind.iam.CredentialIdentity;
import java.util.Objects;

/**
 * Limite por credencial: um balde por credencial e ambiente, com a capacidade da rajada e o
 * reabastecimento contínuo da política ({@link RateLimitPolicyResolver}). Cada requisição consome
 * uma ficha; a recusada não consome outra. Nenhum balde é por IP.
 *
 * <p>O balde segue o caminho comum do {@link ClassLimiter}. A requisição só segue sem limite quando
 * o banco não decide e o mapa local das credenciais não tem lugar para a chave, ou quando a
 * aplicação não tem banco.
 *
 * <p>O {@link #toString()} não mostra a chave do HMAC.
 */
public final class CredentialRateLimiter {

  private final BucketKeys keys;
  private final RateLimitPolicyResolver policies;
  private final ClassLimiter buckets;

  CredentialRateLimiter(BucketKeys keys, RateLimitPolicyResolver policies, ClassLimiter buckets) {
    this.keys = Objects.requireNonNull(keys, "keys");
    this.policies = Objects.requireNonNull(policies, "policies");
    this.buckets = Objects.requireNonNull(buckets, "buckets");
  }

  /** Consome uma ficha do balde da credencial e diz se a requisição segue. */
  public RateLimitDecision consume(CredentialIdentity identity) {
    long deadline = buckets.deadline();
    RateLimitPolicy policy = policies.resolve(identity);
    return buckets.consume(keys.credential(identity, policy), policy, deadline);
  }

  @Override
  public String toString() {
    return "CredentialRateLimiter[redacted]";
  }
}
