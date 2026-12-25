package io.github.okeimind.api.ratelimit;

import io.github.okeimind.api.internal.ratelimit.BucketAdmission;
import io.github.okeimind.api.internal.ratelimit.KeyCoalescer;
import io.github.okeimind.api.internal.ratelimit.LocalBuckets;
import io.github.okeimind.api.internal.ratelimit.StoreResult;
import io.github.okeimind.api.ratelimit.BucketClass.WhenFull;
import java.time.Duration;
import java.util.Objects;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * O caminho comum dos baldes de uma classe. O balde global fica no banco e é consultado pelo {@link
 * KeyCoalescer}: um comando em voo por chave na instância, com o grupo de espera até a capacidade.
 * Quando o banco não decide (disputa da linha, armazenamento fora do ar ou lento, executor sem
 * vaga), decide o balde local da instância, com a mesma política, no mapa que é só desta classe.
 *
 * <p>Com o mapa local no teto, a chave nova segue sem limite ou gasta do balde de transbordo da
 * classe, conforme {@link BucketClass#whenFull()}. Nos dois casos a métrica conta {@code
 * local_full}.
 *
 * <p>A classe pode ter também um teto na tabela ({@link BucketAdmission}). A chave nova que não
 * cabe não cria linha: com {@code overflowKey}, gasta de um balde de transbordo na própria tabela,
 * dividido por todas as instâncias; sem ele, tem o mesmo destino do mapa local no teto. As classes
 * por endereço dão o próprio teto e a própria decisão a cada chave ({@link AddressLimiter}).
 */
final class ClassLimiter {

  private static final long NANOS_PER_SECOND = Duration.ofSeconds(1).toNanos();

  private final BucketClass bucketClass;
  private final LimiterStore store;
  private final LocalBuckets local;
  private final RateLimitSignals signals;
  private final BucketAdmission admission;
  private final byte @Nullable [] overflowKey;

  ClassLimiter(
      BucketClass bucketClass,
      LimiterStore store,
      LocalBuckets local,
      RateLimitSignals signals,
      BucketAdmission admission,
      byte @Nullable [] overflowKey) {
    this.bucketClass = Objects.requireNonNull(bucketClass, "bucketClass");
    this.store = Objects.requireNonNull(store, "store");
    this.local = Objects.requireNonNull(local, "local");
    this.signals = Objects.requireNonNull(signals, "signals");
    this.admission = Objects.requireNonNull(admission, "admission");
    this.overflowKey = overflowKey == null ? null : overflowKey.clone();
  }

  /** O prazo da requisição que chega agora. */
  long deadline() {
    return store.deadline();
  }

  /** Se há armazenamento; sem ele a classe não limita. */
  boolean limits() {
    return store.coalescer() != null;
  }

  /** Reserva uma ficha do balde local {@code key}, sem o banco. */
  LocalBuckets.Attempt reserve(byte[] key, BucketPolicy policy) {
    return local.reserve(key, policy.burst(), policy.perMinute());
  }

  /**
   * Espera do balde {@code key} pelo último saldo que a instância viu, no máximo o tempo de uma
   * ficha; zero se não sabe.
   */
  long knownWait(byte[] key) {
    return local.knownWait(key);
  }

  /** Consome uma ficha do balde {@code key} até {@code deadlineNanos} e diz se passa. */
  RateLimitDecision consume(byte[] key, BucketPolicy policy, long deadlineNanos) {
    return consume(key, policy, deadlineNanos, admission, () -> withoutRow(policy, deadlineNanos));
  }

  /**
   * Como {@link #consume(byte[], BucketPolicy, long)}, com o teto da chave no lugar do da classe.
   *
   * @param refused decide a chave nova que {@code admitted} recusa
   */
  RateLimitDecision consume(
      byte[] key,
      BucketPolicy policy,
      long deadlineNanos,
      BucketAdmission admitted,
      Supplier<RateLimitDecision> refused) {
    KeyCoalescer buckets = store.coalescer();
    if (buckets == null) {
      return new RateLimitDecision.Unlimited();
    }
    StoreResult result =
        buckets.decide(key, policy.burst(), policy.perMinute(), deadlineNanos, admitted);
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
        signals.queueFull(bucketClass);
        yield queueFull(policy);
      }
      case StoreResult.NoRoom noRoom -> refused.get();
      case StoreResult.Failed failed -> {
        signals.storeFailure(bucketClass, failed.failure());
        yield decideLocally(key, policy);
      }
    };
  }

  private RateLimitDecision decideLocally(byte[] key, BucketPolicy policy) {
    LocalBuckets.Decision decision = local.decide(key, policy.burst(), policy.perMinute());
    return decision instanceof LocalBuckets.Decision.Full
        ? withoutRoom(policy)
        : fromLocal(policy, decision);
  }

  /** A chave nova sem lugar na tabela: o balde de transbordo de lá, ou o destino da classe. */
  private RateLimitDecision withoutRow(BucketPolicy policy, long deadlineNanos) {
    byte[] shared = overflowKey;
    if (shared == null) {
      return withoutRoom(policy);
    }
    signals.tableFull(bucketClass);
    return consume(shared, policy, deadlineNanos, BucketAdmission.ANY, () -> withoutRoom(policy));
  }

  /** O destino da chave nova sem lugar, no mapa local ou na tabela, contado na métrica. */
  RateLimitDecision withoutRoom(BucketPolicy policy) {
    signals.localFull(bucketClass);
    return whenFull(policy);
  }

  /** O mesmo destino, sem contar {@code local_full}: sem limite ou balde de transbordo. */
  RateLimitDecision whenFull(BucketPolicy policy) {
    return bucketClass.whenFull() == WhenFull.OVERFLOW
        ? fromLocal(policy, local.decideOverflow(policy.burst(), policy.perMinute()))
        : new RateLimitDecision.Unlimited();
  }

  /**
   * A decisão da {@code position}-ésima requisição do grupo. As aprovadas recebem o saldo como se
   * tivessem consumido uma depois da outra; as outras, 429 com a espera da próxima ficha.
   */
  static RateLimitDecision fromBatch(BucketPolicy policy, int position, StoreResult.Batch batch) {
    if (position < batch.approved()) {
      long remaining = Math.max(0, batch.availableAfter()) + (batch.approved() - 1 - position);
      long reset = remaining > 0 ? 0 : clamp(batch.nanosToNextToken(), policy);
      return new RateLimitDecision.Allowed(
          new RateLimitQuota(policy.perMinute(), remaining, seconds(reset)));
    }
    return limited(policy, batch.nanosToNextToken());
  }

  /** A decisão do balde local; sem lugar para a chave, sem limite. */
  static RateLimitDecision fromLocal(BucketPolicy policy, LocalBuckets.Decision decision) {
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
  static RateLimitDecision queueFull(BucketPolicy policy) {
    return new RateLimitDecision.Limited(
        new RateLimitQuota(policy.perMinute(), 0, 1), Duration.ofSeconds(1));
  }

  private static RateLimitDecision limited(BucketPolicy policy, long nanosToNextToken) {
    long wait = clamp(nanosToNextToken, policy);
    return new RateLimitDecision.Limited(
        new RateLimitQuota(policy.perMinute(), 0, seconds(wait)), Duration.ofNanos(wait));
  }

  /** Entre 1 ns e a janela completa do balde, mesmo com valor absurdo vindo do armazenamento. */
  private static long clamp(long nanos, BucketPolicy policy) {
    return Math.min(Math.max(nanos, 1), policy.window().toNanos());
  }

  /** Segundos arredondados para cima. */
  private static long seconds(long nanos) {
    return (nanos + NANOS_PER_SECOND - 1) / NANOS_PER_SECOND;
  }
}
