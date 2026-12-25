package io.github.okeimind.api.ratelimit;

import io.github.okeimind.api.internal.ratelimit.BucketAdmission;
import io.github.okeimind.api.internal.ratelimit.LocalBuckets;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Limite de uma classe por endereço do cliente: o balde do endereço, com a política da classe e o
 * teto de linhas novas da família dele. O IPv6 gasta também do balde do bloco dele ({@link
 * PrefixBuckets}) e só passa com os dois, também quando o banco não decide. Acima do teto de
 * linhas, o IPv4 novo tem o destino da classe ({@link BucketClass#whenFull()}), e o IPv6 novo gasta
 * do balde local do endereço no lugar da linha ({@link #withoutRow}). O {@link #toString()} não
 * mostra nada.
 */
final class AddressLimiter {

  private final BucketKeys keys;
  private final BucketClass bucketClass;
  private final PerMinutePolicy policy;
  private final ClassLimiter limiter;
  private final AddressAdmission admission;
  private final PrefixBuckets prefixes;

  AddressLimiter(
      BucketKeys keys,
      BucketClass bucketClass,
      PerMinutePolicy policy,
      ClassLimiter limiter,
      AddressAdmission admission,
      PrefixBuckets prefixes) {
    this.keys = Objects.requireNonNull(keys, "keys");
    this.bucketClass = Objects.requireNonNull(bucketClass, "bucketClass");
    this.policy = Objects.requireNonNull(policy, "policy");
    this.limiter = Objects.requireNonNull(limiter, "limiter");
    this.admission = Objects.requireNonNull(admission, "admission");
    this.prefixes = Objects.requireNonNull(prefixes, "prefixes");
  }

  /** O prazo da requisição que chega agora. */
  long deadline() {
    return limiter.deadline();
  }

  /**
   * Consome uma ficha do balde do endereço até {@code deadlineNanos} e diz se passa. O IPv6 precisa
   * também de uma ficha do balde do bloco dele, reservada antes: o bloco sem ficha recusa sem
   * consultar o banco, e a reserva só é gasta se a requisição passa.
   */
  RateLimitDecision consume(ClientAddress address, long deadlineNanos) {
    byte[] key = keys.address(bucketClass, address, policy);
    BucketAdmission admitted = admission.of(address);
    if (address.isIpv4() || !limiter.limits()) {
      return limiter.consume(
          key, policy, deadlineNanos, admitted, () -> limiter.withoutRoom(policy));
    }
    return switch (prefixes.reserve(address, key)) {
      case LocalBuckets.Refused refused -> prefixes.refuse(refused, limiter.knownWait(key));
      case LocalBuckets.NoPlace noPlace ->
          limiter.consume(key, policy, deadlineNanos, admitted, () -> withoutRow(key, null));
      case LocalBuckets.Held held -> {
        try {
          RateLimitDecision decision =
              limiter.consume(key, policy, deadlineNanos, admitted, () -> withoutRow(key, held));
          if (!(decision instanceof RateLimitDecision.Limited)) {
            held.spend();
          }
          yield decision;
        } finally {
          held.release();
        }
      }
    };
  }

  /**
   * O IPv6 sem linha e sem lugar para uma: o balde local do endereço, com a cota da classe, e o do
   * bloco precisam aprovar. O que não tem lugar no mapa dele é trocado pelo destino da classe, uma
   * vez só, e o outro continua valendo. A recusa de um não gasta a ficha do outro.
   *
   * @param block a ficha reservada do bloco, que quem chama gasta ou devolve; {@code null} sem
   *     lugar para ele
   */
  private RateLimitDecision withoutRow(byte[] key, LocalBuckets.@Nullable Held block) {
    RateLimitDecision decision =
        switch (limiter.reserve(key, policy)) {
          case LocalBuckets.Refused refused ->
              ClassLimiter.fromLocal(
                  policy, new LocalBuckets.Decision.Rejected(refused.nanosToNextToken()));
          case LocalBuckets.NoPlace noPlace -> {
            RateLimitDecision destination = limiter.withoutRoom(policy);
            yield block != null && destination instanceof RateLimitDecision.Unlimited
                ? prefixes.spend(block)
                : destination;
          }
          case LocalBuckets.Held own -> {
            try {
              RateLimitDecision destination =
                  block == null ? limiter.whenFull(policy) : new RateLimitDecision.Unlimited();
              yield destination instanceof RateLimitDecision.Limited
                  ? destination
                  : ClassLimiter.fromLocal(policy, own.spend());
            } finally {
              own.release();
            }
          }
        };
    if (block != null && !(decision instanceof RateLimitDecision.Limited)) {
      prefixes.passedWithoutRow();
    }
    return decision;
  }

  @Override
  public String toString() {
    return "AddressLimiter[redacted]";
  }
}
