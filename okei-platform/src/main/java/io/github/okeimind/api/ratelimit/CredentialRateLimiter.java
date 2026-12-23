package io.github.okeimind.api.ratelimit;

import io.github.okeimind.api.internal.ratelimit.KeyCoalescer;
import io.github.okeimind.api.internal.ratelimit.LocalBuckets;
import io.github.okeimind.api.internal.ratelimit.StoreResult;
import io.github.okeimind.iam.CredentialIdentity;
import java.time.Duration;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Limite por credencial: um balde por credencial e ambiente, com a capacidade da rajada e o
 * reabastecimento contínuo da política ({@link RateLimitPolicyResolver}). Cada requisição consome
 * uma ficha; a recusada não consome outra. Nenhum balde é por IP.
 *
 * <p>O balde global fica no banco e é consultado pelo {@link KeyCoalescer}: um comando em voo por
 * chave na instância, com o grupo de espera até a capacidade. Quando o banco não decide (disputa da
 * linha, armazenamento fora do ar ou lento, executor sem vaga), decide o balde local da instância
 * ({@link LocalBuckets}), com a mesma política. A requisição só segue sem limite quando o balde
 * local não tem lugar para a chave, ou quando a aplicação não tem banco.
 *
 * <p>O {@link #toString()} não mostra a chave do HMAC.
 */
public final class CredentialRateLimiter implements AutoCloseable {

  /** Classe do balde nas métricas e no log. */
  static final String BUCKET_CLASS = "credential";

  private static final long NANOS_PER_SECOND = Duration.ofSeconds(1).toNanos();

  private final BucketKeys keys;
  private final RateLimitPolicyResolver policies;
  private final @Nullable KeyCoalescer store;
  private final LocalBuckets local;
  private final RateLimitSignals signals;
  private final Duration timeout;
  private final AutoCloseable resources;

  CredentialRateLimiter(
      BucketKeys keys,
      RateLimitPolicyResolver policies,
      @Nullable KeyCoalescer store,
      LocalBuckets local,
      RateLimitSignals signals,
      Duration timeout,
      AutoCloseable resources) {
    this.keys = Objects.requireNonNull(keys, "keys");
    this.policies = Objects.requireNonNull(policies, "policies");
    this.store = store;
    this.local = Objects.requireNonNull(local, "local");
    this.signals = Objects.requireNonNull(signals, "signals");
    this.timeout = Objects.requireNonNull(timeout, "timeout");
    this.resources = Objects.requireNonNull(resources, "resources");
  }

  /** Consome uma ficha do balde da credencial e diz se a requisição segue. */
  public RateLimitDecision consume(CredentialIdentity identity) {
    long deadline = System.nanoTime() + timeout.toNanos();
    KeyCoalescer buckets = store;
    if (buckets == null) {
      return new RateLimitDecision.Unlimited();
    }
    RateLimitPolicy policy = policies.resolve(identity);
    byte[] key = keys.credential(identity, policy);
    StoreResult result = buckets.decide(key, policy.burst(), policy.perMinute(), deadline);
    return switch (result) {
      case StoreResult.Measured measured -> {
        StoreResult.Batch batch = measured.batch();
        local.recordSeen(
            key,
            policy.burst(),
            policy.perMinute(),
            batch.availableAfter(),
            batch.operationNanos());
        yield fromBatch(policy, measured.position(), batch);
      }
      case StoreResult.QueueFull full -> {
        signals.queueFull(BUCKET_CLASS);
        yield queueFull(policy);
      }
      case StoreResult.Failed failed -> {
        signals.storeFailure(BUCKET_CLASS, failed.failure());
        LocalBuckets.Decision decision = local.decide(key, policy.burst(), policy.perMinute());
        if (decision instanceof LocalBuckets.Decision.Full) {
          signals.localFull(BUCKET_CLASS);
        }
        yield fromLocal(policy, decision);
      }
    };
  }

  /**
   * A decisão da {@code position}-ésima requisição do grupo. As aprovadas recebem o saldo como se
   * tivessem consumido uma depois da outra; as outras, 429 com a espera da próxima ficha.
   */
  static RateLimitDecision fromBatch(
      RateLimitPolicy policy, int position, StoreResult.Batch batch) {
    if (position < batch.approved()) {
      long remaining = Math.max(0, batch.availableAfter()) + (batch.approved() - 1 - position);
      long reset = remaining > 0 ? 0 : clamp(batch.nanosToNextToken(), policy);
      return new RateLimitDecision.Allowed(
          new RateLimitQuota(policy.perMinute(), remaining, seconds(reset)));
    }
    return limited(policy, batch.nanosToNextToken());
  }

  /** A decisão do balde local; sem lugar para a chave, sem limite. */
  static RateLimitDecision fromLocal(RateLimitPolicy policy, LocalBuckets.Decision decision) {
    return switch (decision) {
      case LocalBuckets.Decision.Approved approved ->
          new RateLimitDecision.Allowed(
              new RateLimitQuota(
                  policy.perMinute(),
                  approved.remaining(),
                  approved.remaining() > 0
                      ? 0
                      : seconds(clamp(approved.nanosToNextToken(), policy))));
      case LocalBuckets.Decision.Rejected rejected -> limited(policy, rejected.nanosToNextToken());
      case LocalBuckets.Decision.Full full -> new RateLimitDecision.Unlimited();
    };
  }

  /** O grupo da chave está cheio: 429 com {@code Retry-After: 1}, sem consumir ficha. */
  static RateLimitDecision queueFull(RateLimitPolicy policy) {
    return new RateLimitDecision.Limited(
        new RateLimitQuota(policy.perMinute(), 0, 1), Duration.ofSeconds(1));
  }

  private static RateLimitDecision limited(RateLimitPolicy policy, long nanosToNextToken) {
    long wait = clamp(nanosToNextToken, policy);
    return new RateLimitDecision.Limited(
        new RateLimitQuota(policy.perMinute(), 0, seconds(wait)), Duration.ofNanos(wait));
  }

  /** Entre 1 ns e a janela completa do balde, mesmo com valor absurdo vindo do armazenamento. */
  private static long clamp(long nanos, RateLimitPolicy policy) {
    return Math.min(Math.max(nanos, 1), policy.window().toNanos());
  }

  /** Segundos arredondados para cima. */
  private static long seconds(long nanos) {
    return (nanos + NANOS_PER_SECOND - 1) / NANOS_PER_SECOND;
  }

  @Override
  public void close() throws Exception {
    resources.close();
  }

  @Override
  public String toString() {
    return "CredentialRateLimiter[redacted]";
  }
}
