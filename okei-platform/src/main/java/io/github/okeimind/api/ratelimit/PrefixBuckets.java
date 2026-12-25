package io.github.okeimind.api.ratelimit;

import io.github.okeimind.api.internal.ratelimit.LocalBuckets;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Baldes por bloco de {@value #PREFIX_BITS} bits do IPv6 de uma classe por endereço, em memória da
 * instância. Decidem o endereço IPv6 novo que chega com o teto de linhas novas da classe esgotado:
 * quem percorre as redes de 64 bits de um bloco gasta só o balde dele, e quem chega de outro bloco
 * tem o seu. Nada vai ao banco.
 *
 * <p>A política é a da classe multiplicada por um fator, porque o bloco inteiro divide o balde, e
 * uma operadora móvel dá uma rede de 64 bits a cada aparelho. O mapa tem teto de blocos; o bloco
 * que o tempo encheu de novo sai. A chave do mapa é o mesmo HMAC das outras: o endereço não fica em
 * claro na memória. O {@link #toString()} não mostra nada.
 */
final class PrefixBuckets {

  /** Bits do endereço que identificam o bloco. */
  static final int PREFIX_BITS = 48;

  private final BucketKeys keys;
  private final BucketClass bucketClass;
  private final PerMinutePolicy policy;
  private final LocalBuckets buckets;
  private final RateLimitSignals signals;

  /**
   * @param policy a política do bloco, já com o fator
   * @param buckets um mapa só desta classe e deste uso
   */
  PrefixBuckets(
      BucketKeys keys,
      BucketClass bucketClass,
      PerMinutePolicy policy,
      LocalBuckets buckets,
      RateLimitSignals signals) {
    this.keys = Objects.requireNonNull(keys, "keys");
    this.bucketClass = Objects.requireNonNull(bucketClass, "bucketClass");
    this.policy = Objects.requireNonNull(policy, "policy");
    this.buckets = Objects.requireNonNull(buckets, "buckets");
    this.signals = Objects.requireNonNull(signals, "signals");
  }

  /**
   * Consome uma ficha do balde do bloco do endereço. Sem lugar para o bloco no mapa, {@code
   * mapFull} decide.
   */
  RateLimitDecision consume(ClientAddress address, Supplier<RateLimitDecision> mapFull) {
    byte[] key = keys.address(bucketClass, address.withPrefix(PREFIX_BITS), policy);
    LocalBuckets.Decision decision = buckets.decide(key, policy.burst(), policy.perMinute());
    if (decision instanceof LocalBuckets.Decision.Full) {
      signals.prefixFull(bucketClass);
      return mapFull.get();
    }
    signals.prefixBucket(bucketClass);
    return ClassLimiter.fromLocal(policy, decision);
  }

  /** Blocos no mapa agora. */
  int size() {
    return buckets.size();
  }

  @Override
  public String toString() {
    return "PrefixBuckets[redacted]";
  }
}
