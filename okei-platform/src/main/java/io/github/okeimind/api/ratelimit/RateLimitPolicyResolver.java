package io.github.okeimind.api.ratelimit;

import io.github.okeimind.iam.CredentialIdentity;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Objects;

/**
 * Política de limite de cada requisição, a partir da {@link RateLimitPolicySource}. Valor que a
 * {@link RateLimitPolicy} recusa (abaixo do piso de 60 por minuto, rajada menor que 1 ou maior que
 * o limite por minuto) vira a política padrão e incrementa o contador {@value
 * #INVALID_POLICY_METRIC}, sem rótulo e sem dado de tenant. Nunca devolve política abaixo do piso.
 */
public final class RateLimitPolicyResolver {

  /** Contador das políticas inválidas trocadas pelo padrão. */
  public static final String INVALID_POLICY_METRIC = "okei.ratelimit.invalid_policy";

  private final RateLimitPolicySource source;
  private final Counter invalid;

  public RateLimitPolicyResolver(RateLimitPolicySource source, MeterRegistry registry) {
    this.source = Objects.requireNonNull(source, "source");
    this.invalid = registry.counter(INVALID_POLICY_METRIC);
  }

  /** A política da requisição; o padrão quando a fonte devolve valor inválido. */
  public RateLimitPolicy resolve(CredentialIdentity identity) {
    RateLimitPolicySource.Values values = source.valuesFor(identity);
    try {
      return new RateLimitPolicy(values.perMinute(), values.burst());
    } catch (IllegalArgumentException refused) {
      invalid.increment();
      return RateLimitPolicy.DEFAULT;
    }
  }
}
