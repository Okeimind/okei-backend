package io.github.okeimind.api.ratelimit;

import io.github.okeimind.api.internal.ratelimit.LocalBuckets;
import java.util.Arrays;
import java.util.Objects;

/**
 * Baldes por bloco de {@value #PREFIX_BITS} bits do IPv6 de uma classe por endereço, em memória da
 * instância. Toda requisição IPv6 da classe precisa de uma ficha do bloco, além da ficha do balde
 * da rede dela: quem percorre as redes de um bloco tem, somadas, a cota do bloco, e quem chega de
 * outro bloco tem a sua. Nada vai ao banco.
 *
 * <p>A política é a da classe multiplicada por um fator, porque uma operadora móvel dá uma rede de
 * 64 bits a cada aparelho, e o bloco inteiro divide o balde. O mapa tem teto de blocos; o bloco que
 * o tempo encheu de novo sai. A chave do mapa é um pedaço do mesmo HMAC das outras: o endereço não
 * fica em claro na memória. O {@link #toString()} não mostra nada.
 */
final class PrefixBuckets {

  /** Bits do endereço que identificam o bloco. */
  static final int PREFIX_BITS = 48;

  /** Bytes do HMAC na chave do mapa: 128 bits não colidem na prática, e o mapa fica menor. */
  private static final int KEY_BYTES = 16;

  private final BucketKeys keys;
  private final BucketClass bucketClass;
  private final PerMinutePolicy policy;
  private final LocalBuckets buckets;
  private final PrefixNetworks networks;
  private final RateLimitSignals signals;

  /**
   * @param policy a política do bloco, já com o fator
   * @param buckets um mapa só desta classe e deste uso
   * @param networks a contagem de redes desta classe
   */
  PrefixBuckets(
      BucketKeys keys,
      BucketClass bucketClass,
      PerMinutePolicy policy,
      LocalBuckets buckets,
      PrefixNetworks networks,
      RateLimitSignals signals) {
    this.keys = Objects.requireNonNull(keys, "keys");
    this.bucketClass = Objects.requireNonNull(bucketClass, "bucketClass");
    this.policy = Objects.requireNonNull(policy, "policy");
    this.buckets = Objects.requireNonNull(buckets, "buckets");
    this.networks = Objects.requireNonNull(networks, "networks");
    this.signals = Objects.requireNonNull(signals, "signals");
  }

  /**
   * Reserva uma ficha do balde do bloco do endereço, e conta a rede.
   *
   * @param networkKey a chave do balde da rede
   */
  LocalBuckets.Attempt reserve(ClientAddress address, byte[] networkKey) {
    byte[] key =
        Arrays.copyOf(
            keys.address(bucketClass, address.withPrefix(PREFIX_BITS), policy), KEY_BYTES);
    networks.seen(key, networkKey, level -> signals.prefixNetworks(bucketClass, level));
    LocalBuckets.Attempt attempt = buckets.reserve(key, policy.burst(), policy.perMinute());
    if (attempt instanceof LocalBuckets.NoPlace) {
      signals.prefixFull(bucketClass);
    }
    return attempt;
  }

  /**
   * O 429 do bloco, com a maior espera: a dele ou {@code networkWait}, a do balde da rede quando a
   * instância já sabe que ele também está vazio.
   */
  RateLimitDecision refuse(LocalBuckets.Refused refused, long networkWait) {
    signals.prefixRefused(bucketClass);
    long wait = Math.max(refused.nanosToNextToken(), networkWait);
    return ClassLimiter.fromLocal(policy, new LocalBuckets.Decision.Rejected(wait));
  }

  /** Gasta a ficha reservada e aprova com o saldo do bloco. */
  RateLimitDecision spend(LocalBuckets.Held held) {
    return ClassLimiter.fromLocal(policy, held.spend());
  }

  /** Conta a rede sem linha que passou com a ficha do bloco. */
  void passedWithoutRow() {
    signals.prefixBucket(bucketClass);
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
