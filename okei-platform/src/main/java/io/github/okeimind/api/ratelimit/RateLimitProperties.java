package io.github.okeimind.api.ratelimit;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuração do limite de requisições, em {@code okei.api.rate-limit}. A chave do HMAC do balde
 * ({@code okei.api.rate-limit.bucket-key}) não passa por aqui: quem a lê é o {@code HmacKeys}.
 *
 * @param storeTimeout tempo máximo de cada consulta do limitador ao armazenamento dos baldes; acima
 *     dele, a requisição segue sem limite
 */
@ConfigurationProperties("okei.api.rate-limit")
public record RateLimitProperties(@DefaultValue("200ms") Duration storeTimeout) {

  public RateLimitProperties {
    if (storeTimeout.isNegative() || storeTimeout.isZero()) {
      throw new IllegalArgumentException("okei.api.rate-limit.store-timeout must be positive");
    }
  }
}
