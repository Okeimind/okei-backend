package io.github.okeimind.api.ratelimit;

import io.github.bucket4j.ConsumptionProbe;
import io.github.okeimind.api.internal.ratelimit.BucketStateRepository;
import io.github.okeimind.iam.RequestActor;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Limite por credencial: um balde por credencial e ambiente, com a capacidade da rajada e o
 * reabastecimento contínuo da política ({@link RateLimitPolicyResolver}). Cada requisição consome
 * uma ficha; a recusada não consome outra. Nenhum balde é por IP.
 *
 * <p>Sem armazenamento (aplicação sem banco) ou com falha dele ({@link StoreGuard}), a decisão é
 * {@link RateLimitDecision.Unlimited}: a requisição segue sem limite e nunca recebe 429.
 *
 * <p>O {@link #toString()} não mostra a chave do HMAC.
 */
public final class CredentialRateLimiter implements AutoCloseable {

  /** Classe do balde nas métricas e no log. */
  static final String BUCKET_CLASS = "credential";

  private static final long NANOS_PER_SECOND = Duration.ofSeconds(1).toNanos();

  private final BucketKeys keys;
  private final RateLimitPolicyResolver policies;
  private final @Nullable BucketStateRepository store;
  private final StoreGuard guard;

  CredentialRateLimiter(
      BucketKeys keys,
      RateLimitPolicyResolver policies,
      @Nullable BucketStateRepository store,
      StoreGuard guard) {
    this.keys = Objects.requireNonNull(keys, "keys");
    this.policies = Objects.requireNonNull(policies, "policies");
    this.store = store;
    this.guard = Objects.requireNonNull(guard, "guard");
  }

  /** Consome uma ficha do balde da credencial do ator e diz se a requisição segue. */
  public RateLimitDecision consume(RequestActor actor) {
    BucketStateRepository buckets = store;
    if (buckets == null) {
      return new RateLimitDecision.Unlimited();
    }
    RateLimitPolicy policy = policies.resolve(actor);
    byte[] key = keys.credential(actor, policy);
    Optional<ConsumptionProbe> probe =
        guard.call(BUCKET_CLASS, () -> buckets.tryConsume(key, policy.burst(), policy.perMinute()));
    return probe
        .map(consumed -> decide(policy, consumed))
        .orElseGet(RateLimitDecision.Unlimited::new);
  }

  /**
   * A decisão e a cota a partir do resultado do balde. O {@code Retry-After} e o {@code
   * X-RateLimit-Reset} ficam entre 1 segundo e a janela completa do balde, mesmo com valor absurdo
   * vindo do armazenamento.
   */
  static RateLimitDecision decide(RateLimitPolicy policy, ConsumptionProbe probe) {
    long remaining = Math.max(0, probe.getRemainingTokens());
    long window = policy.window().toNanos();
    if (probe.isConsumed()) {
      long reset = 0;
      if (remaining == 0) {
        // Com o reabastecimento contínuo, o balde vazio enche em (capacidade - 1) fichas inteiras
        // depois da próxima; o que sobra é a espera da próxima ficha.
        long untilFull = probe.getNanosToWaitForReset();
        long others = Math.multiplyExact(policy.burst() - 1, policy.perToken().toNanos());
        reset = clamp(untilFull - others, 1, window);
      }
      return new RateLimitDecision.Allowed(
          new RateLimitQuota(policy.perMinute(), remaining, seconds(reset)));
    }
    long wait = clamp(probe.getNanosToWaitForRefill(), 1, window);
    return new RateLimitDecision.Limited(
        new RateLimitQuota(policy.perMinute(), remaining, seconds(wait)), Duration.ofNanos(wait));
  }

  private static long clamp(long nanos, long min, long max) {
    return Math.min(Math.max(nanos, min), max);
  }

  /** Segundos arredondados para cima. */
  private static long seconds(long nanos) {
    return (nanos + NANOS_PER_SECOND - 1) / NANOS_PER_SECOND;
  }

  @Override
  public void close() {
    guard.close();
  }

  @Override
  public String toString() {
    return "CredentialRateLimiter[redacted]";
  }
}
