package io.github.okeimind.api.ratelimit;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuração do limite de requisições, em {@code okei.api.rate-limit}. A chave do HMAC do balde
 * ({@code okei.api.rate-limit.bucket-key}) não passa por aqui: quem a lê é o {@code HmacKeys}.
 *
 * @param storeTimeout prazo de cada requisição no limitador, contado da chegada, com a espera no
 *     grupo da chave incluída; vencido, a requisição é decidida pelo balde local
 * @param poolSize conexões do pool próprio do limitador, e vagas do executor dele
 * @param poolMinimumIdle conexões que esse pool mantém sem uso, prontas para a rajada depois de um
 *     tempo parado; num pool menor que isso, o tamanho dele
 * @param lockTimeout {@code lock_timeout} da sessão das conexões do limitador; acima dele, a
 *     disputa pela linha termina em 55P03
 * @param statementTimeout {@code statement_timeout} da sessão das conexões do limitador
 * @param connectTimeout prazo do driver para abrir o TCP até o banco, em segundos inteiros
 * @param socketTimeout prazo do driver para cada resposta do servidor, em segundos inteiros e acima
 *     do {@code statement_timeout}; é o que devolve a vaga do executor com o banco parado
 * @param loginTimeout prazo do driver para a abertura inteira, em segundos inteiros
 * @param localMaxKeys teto de chaves do mapa de baldes locais das credenciais; cheio, a requisição
 *     que precisa de um balde local novo segue sem limite
 */
@ConfigurationProperties("okei.api.rate-limit")
public record RateLimitProperties(
    @DefaultValue("200ms") Duration storeTimeout,
    @DefaultValue("4") int poolSize,
    @DefaultValue("2") int poolMinimumIdle,
    @DefaultValue("100ms") Duration lockTimeout,
    @DefaultValue("150ms") Duration statementTimeout,
    @DefaultValue("1s") Duration connectTimeout,
    @DefaultValue("1s") Duration socketTimeout,
    @DefaultValue("1s") Duration loginTimeout,
    @DefaultValue("100000") int localMaxKeys) {

  public RateLimitProperties {
    positive(storeTimeout, "store-timeout");
    positive(lockTimeout, "lock-timeout");
    positive(statementTimeout, "statement-timeout");
    if (poolSize < 1) {
      throw new IllegalArgumentException("okei.api.rate-limit.pool-size must be at least 1");
    }
    if (poolMinimumIdle < 1) {
      throw new IllegalArgumentException(
          "okei.api.rate-limit.pool-minimum-idle must be at least 1");
    }
    if (localMaxKeys < 1) {
      throw new IllegalArgumentException("okei.api.rate-limit.local-max-keys must be at least 1");
    }
  }

  private static void positive(Duration value, String name) {
    if (value.isNegative() || value.isZero()) {
      throw new IllegalArgumentException("okei.api.rate-limit." + name + " must be positive");
    }
  }
}
