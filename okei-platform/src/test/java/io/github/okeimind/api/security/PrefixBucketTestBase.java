package io.github.okeimind.api.security;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.TestRoutesSecurity;
import io.github.okeimind.api.ratelimit.PublicRouteTestController;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

/**
 * Base dos testes do balde por bloco de 48 bits pelo servidor real e com o banco, com o teto de
 * linhas novas do IPv6 em 5 por classe. O fator do bloco é 16, e não o padrão, para um ataque caber
 * em 1.100 requisições; o padrão fica com o {@link PrefixBucketAggregateIT}. O endereço do cliente
 * chega no {@code X-Forwarded-For} de um proxy confiável, que aqui é a própria máquina.
 */
@Import({TestRoutesSecurity.class, PublicRouteTestController.class})
@TestPropertySource(
    properties = {
      "okei.ratelimit.trusted-proxies=127.0.0.0/8,::1/128",
      "okei.ratelimit.prefix-bucket-factor=16",
      "okei.ratelimit.public-routes.token-and-otp.max-new-buckets-per-minute.ipv6=5",
      "okei.ratelimit.public-routes.sign.max-new-buckets-per-minute.ipv6=5",
      "okei.ratelimit.public-routes.validate-by-code.max-new-buckets-per-minute.ipv6=5",
      "okei.ratelimit.public-routes.validate-by-file.max-new-buckets-per-minute.ipv6=5",
      "okei.ratelimit.auth-failures.per-ip.max-new-buckets-per-minute.ipv6=5",
      "okei.api.rate-limit.lock-timeout=5s"
    })
abstract class PrefixBucketTestBase extends ApiTestBase {

  static final int CEILING = 5;
  static final int FACTOR = 16;

  /** Redes de 64 bits de cada ataque, mais do que as 1.000 linhas novas do teto padrão. */
  static final int ATTACK = 1_100;

  /** Uma rota de cada classe por endereço, com o valor por minuto dela. */
  enum Route {
    TOKEN("POST", PublicRouteTestController.TOKEN, 30, 200, "public_token_otp"),
    SIGN("POST", PublicRouteTestController.SIGN, 30, 200, "public_sign"),
    CODE("GET", PublicRouteTestController.BY_CODE, 20, 200, "public_validator_code"),
    FILE("POST", PublicRouteTestController.BY_FILE, 5, 200, "public_validator_file"),
    /** Falha sem chave legível, que conta só no balde do endereço. */
    FAILURE("GET", "/v1/test/baits", 30, 401, "auth_failure_ip");

    final String method;
    final String path;
    final int perMinute;
    final int served;
    final String bucket;

    Route(String method, String path, int perMinute, int served, String bucket) {
      this.method = method;
      this.path = path;
      this.perMinute = perMinute;
      this.served = served;
      this.bucket = bucket;
    }

    /** As requisições seguidas que o balde de um bloco aprova. */
    int blockQuota() {
      return FACTOR * perMinute;
    }
  }

  /** O teto de linhas novas e os baldes que outro teste usou voltam cheios. */
  @BeforeEach
  void passTheWindow() {
    clock.advance(Duration.ofMinutes(2));
  }

  HttpResponse<String> send(Route route, String client) {
    return http.send(route.method, route.path, Map.of("X-Forwarded-For", client), null);
  }

  /** Se a requisição passou do limite; o que não é a resposta normal da rota tem de ser 429. */
  boolean served(Route route, String client) {
    int status = send(route, client).statusCode();
    if (status != route.served) {
      assertThat(status).as(route.name()).isEqualTo(429);
    }
    return status == route.served;
  }

  /** Quantas de {@code requests} passam, cada uma de uma rede de 64 bits do bloco. */
  int served(Route route, String block, int requests) {
    int served = 0;
    for (int i = 0; i < requests; i++) {
      served += served(route, network(block, i)) ? 1 : 0;
    }
    return served;
  }

  /** Um endereço da {@code i}-ésima rede de 64 bits do bloco. */
  static String network(String block, int i) {
    return block + ":" + Integer.toHexString(i + 1) + "::1";
  }
}
