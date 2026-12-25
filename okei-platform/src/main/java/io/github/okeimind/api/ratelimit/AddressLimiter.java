package io.github.okeimind.api.ratelimit;

import java.util.Objects;

/**
 * Limite de uma classe por endereço do cliente: o balde do endereço, com a política da classe e o
 * teto de linhas novas da família dele. O {@link #toString()} não mostra nada.
 */
final class AddressLimiter {

  private final BucketKeys keys;
  private final BucketClass bucketClass;
  private final PerMinutePolicy policy;
  private final ClassLimiter limiter;
  private final AddressAdmission admission;

  AddressLimiter(
      BucketKeys keys,
      BucketClass bucketClass,
      PerMinutePolicy policy,
      ClassLimiter limiter,
      AddressAdmission admission) {
    this.keys = Objects.requireNonNull(keys, "keys");
    this.bucketClass = Objects.requireNonNull(bucketClass, "bucketClass");
    this.policy = Objects.requireNonNull(policy, "policy");
    this.limiter = Objects.requireNonNull(limiter, "limiter");
    this.admission = Objects.requireNonNull(admission, "admission");
  }

  /** O prazo da requisição que chega agora. */
  long deadline() {
    return limiter.deadline();
  }

  /** Consome uma ficha do balde do endereço até {@code deadlineNanos} e diz se passa. */
  RateLimitDecision consume(ClientAddress address, long deadlineNanos) {
    byte[] key = keys.address(bucketClass, address, policy);
    return limiter.consume(key, policy, deadlineNanos, admission.of(address));
  }

  @Override
  public String toString() {
    return "AddressLimiter[redacted]";
  }
}
