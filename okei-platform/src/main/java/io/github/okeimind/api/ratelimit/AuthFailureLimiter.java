package io.github.okeimind.api.ratelimit;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Limite das falhas de autenticação da {@code /v1}: um balde por endereço do cliente e um por
 * {@code key_id} apresentado, exista a credencial ou não. É consultado só depois de a autenticação
 * falhar, com a comparação do segredo já feita; a credencial correta nunca passa por aqui e por
 * isso nunca é recusada por estes baldes.
 *
 * <p>Os baldes de {@code key_id} têm teto na tabela e de linhas novas por minuto, porque quem chama
 * inventa a chave: acima de um deles, as chaves novas dividem um balde de transbordo. O {@link
 * #toString()} não mostra nada.
 */
public final class AuthFailureLimiter {

  private final BucketKeys keys;
  private final ClientIpResolver addresses;
  private final ClassLimiter byAddress;
  private final PerMinutePolicy addressPolicy;
  private final ClassLimiter byKeyId;
  private final PerMinutePolicy keyIdPolicy;

  AuthFailureLimiter(
      BucketKeys keys,
      ClientIpResolver addresses,
      ClassLimiter byAddress,
      PerMinutePolicy addressPolicy,
      ClassLimiter byKeyId,
      PerMinutePolicy keyIdPolicy) {
    this.keys = Objects.requireNonNull(keys, "keys");
    this.addresses = Objects.requireNonNull(addresses, "addresses");
    this.byAddress = Objects.requireNonNull(byAddress, "byAddress");
    this.addressPolicy = Objects.requireNonNull(addressPolicy, "addressPolicy");
    this.byKeyId = Objects.requireNonNull(byKeyId, "byKeyId");
    this.keyIdPolicy = Objects.requireNonNull(keyIdPolicy, "keyIdPolicy");
  }

  /**
   * Conta uma falha nos dois baldes, também no segundo quando o primeiro já esgotou, e devolve a
   * espera do 429, a maior das duas. Vazio: a resposta é o 401.
   *
   * @param keyId o {@code key_id} apresentado; nulo quando a requisição não trouxe uma chave
   *     legível, e só o balde do endereço conta
   */
  public Optional<Duration> failed(HttpServletRequest request, @Nullable String keyId) {
    long deadline = byAddress.deadline();
    Duration wait =
        waitOf(
            byAddress.consume(
                keys.address(
                    BucketClass.AUTH_FAILURE_IP, addresses.resolve(request), addressPolicy),
                addressPolicy,
                deadline));
    if (keyId != null) {
      Duration other =
          waitOf(byKeyId.consume(keys.keyId(keyId, keyIdPolicy), keyIdPolicy, deadline));
      wait = other.compareTo(wait) > 0 ? other : wait;
    }
    return wait.isZero() ? Optional.empty() : Optional.of(wait);
  }

  private static Duration waitOf(RateLimitDecision decision) {
    return decision instanceof RateLimitDecision.Limited limited
        ? limited.retryAfter()
        : Duration.ZERO;
  }

  @Override
  public String toString() {
    return "AuthFailureLimiter[redacted]";
  }
}
