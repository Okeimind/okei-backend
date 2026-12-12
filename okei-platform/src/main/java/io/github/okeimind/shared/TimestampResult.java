package io.github.okeimind.shared;

import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;

/**
 * Carimbo do tempo RFC 3161 já conferido pela {@link TimestampPort}.
 *
 * @param environment ambiente em que o carimbo foi pedido e conferido
 * @param token {@code TimeStampToken} em DER, como a TSA o assinou
 * @param genTime instante do carimbo, lido do token
 * @param policyOid política da TSA gravada no token
 * @param digestAlgorithm algoritmo do resumo carimbado, no nome do JCA ({@code SHA-256}, {@code
 *     SHA-384} ou {@code SHA-512})
 * @param digest resumo carimbado
 */
public record TimestampResult(
    TimestampEnvironment environment,
    byte[] token,
    Instant genTime,
    String policyOid,
    String digestAlgorithm,
    byte[] digest) {

  public TimestampResult {
    Objects.requireNonNull(environment, "environment");
    token = Objects.requireNonNull(token, "token").clone();
    Objects.requireNonNull(genTime, "genTime");
    Objects.requireNonNull(policyOid, "policyOid");
    Objects.requireNonNull(digestAlgorithm, "digestAlgorithm");
    digest = Objects.requireNonNull(digest, "digest").clone();
  }

  @Override
  public byte[] token() {
    return token.clone();
  }

  @Override
  public byte[] digest() {
    return digest.clone();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof TimestampResult that
        && environment == that.environment
        && Arrays.equals(token, that.token)
        && genTime.equals(that.genTime)
        && policyOid.equals(that.policyOid)
        && digestAlgorithm.equals(that.digestAlgorithm)
        && Arrays.equals(digest, that.digest);
  }

  @Override
  public int hashCode() {
    return Objects.hash(environment, Arrays.hashCode(token), genTime);
  }

  /** Sem o token e sem o resumo, para não irem a log por engano. */
  @Override
  public String toString() {
    return "TimestampResult[environment="
        + environment.value()
        + ", genTime="
        + genTime
        + ", policyOid="
        + policyOid
        + ", digestAlgorithm="
        + digestAlgorithm
        + "]";
  }
}
