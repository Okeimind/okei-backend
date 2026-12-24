package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiHttp.json;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.TestRoutesSecurity;
import io.github.okeimind.api.ratelimit.PublicRouteTestController;
import io.github.okeimind.api.ratelimit.RateLimitHeaders;
import io.github.okeimind.api.security.RateLimitIT.RemoteAddressFromTheTest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Limite por endereço numa rota pública de teste, pelo servidor real e com o banco: o {@code
 * X-Forwarded-For} forjado por uma conexão qualquer não muda o balde; o do proxy confiável escolhe
 * a entrada mais à direita fora da lista; e o IPv6 conta pela rede de 64 bits. O proxy confiável é
 * um endereço de documentação, que o teste põe no lugar do endereço da conexão.
 */
@Import({
  RemoteAddressFromTheTest.class,
  TestRoutesSecurity.class,
  PublicRouteTestController.class,
  RateLimitForwardedForIT.StaticAsset.class
})
@TestPropertySource(properties = "okei.ratelimit.trusted-proxies=192.0.2.128/25")
class RateLimitForwardedForIT extends ApiTestBase {

  /** O papel {@code api} não serve arquivo: este faz as vezes do recurso de uma página. */
  @TestConfiguration(proxyBeanMethods = false)
  static class StaticAsset implements WebMvcConfigurer {

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
      registry
          .addResourceHandler("/test/public/*.txt")
          .addResourceLocations("classpath:/static/test/public/");
    }
  }

  private static final String PROXY = "192.0.2.200";
  private static final int PER_MINUTE = 30;

  /**
   * O balde local guarda o gasto do teste anterior e decide se o banco passar do prazo: um minuto
   * depois, ele está cheio.
   */
  @BeforeEach
  void refillTheLocalBuckets() {
    clock.advance(Duration.ofMinutes(1));
  }

  @Test
  void forgedHeaderDoesNotChangeTheBucketOfTheConnection() {
    for (int i = 0; i < 1_000; i++) {
      HttpResponse<String> response = sign(null, documentationAddress(i));
      assertThat(response.statusCode())
          .as("request %d", i + 1)
          .isEqualTo(i < PER_MINUTE ? 200 : 429);
    }
    assertThat(db.rateLimitBucketKeys()).hasSize(1);
  }

  @Test
  void refusalHasTheErrorModelAndRetryAfterWithoutTheCredentialQuota() {
    for (int i = 0; i < PER_MINUTE; i++) {
      assertThat(sign("203.0.113.7", null).statusCode()).isEqualTo(200);
    }
    int calls = PublicRouteTestController.CALLS.get();

    HttpResponse<String> refused = sign("203.0.113.7", null);

    assertThat(refused.statusCode()).isEqualTo(429);
    assertThat(refused.headers().firstValue("Retry-After")).contains("2");
    assertThat(json(refused).path("error").path("code").asString()).isEqualTo("rate_limited");
    assertThat(json(refused).path("request_id").asString())
        .isEqualTo(refused.headers().firstValue("X-Request-Id").orElseThrow());
    assertThat(refused.headers().map())
        .doesNotContainKeys(
            RateLimitHeaders.LIMIT, RateLimitHeaders.REMAINING, RateLimitHeaders.RESET);
    assertThat(PublicRouteTestController.CALLS.get()).isEqualTo(calls);

    clock.advance(Duration.ofSeconds(2));
    assertThat(sign("203.0.113.7", null).statusCode()).isEqualTo(200);
    assertThat(sign("203.0.113.7", null).statusCode()).isEqualTo(429);
  }

  @Test
  void trustedProxyChoosesTheRightmostEntryOutsideTheList() {
    for (int i = 0; i < PER_MINUTE; i++) {
      assertThat(sign(PROXY, documentationAddress(i) + ", 203.0.113.7").statusCode())
          .isEqualTo(200);
    }
    assertThat(sign(PROXY, "198.51.100.9, 203.0.113.7").statusCode()).isEqualTo(429);
    // O mesmo cliente direto, sem o proxy, é o mesmo balde.
    assertThat(sign("203.0.113.7", null).statusCode()).isEqualTo(429);
    // Quem estava à esquerda e o próprio proxy não gastaram nada.
    assertThat(sign("198.51.100.9", null).statusCode()).isEqualTo(200);
    assertThat(sign(PROXY, null).statusCode()).isEqualTo(200);
  }

  /** Com o balde esgotado, o que o cliente escreve à esquerda não o leva ao balde do proxy. */
  @Test
  void anythingToTheLeftOfAnExhaustedClientStaysInItsBucket() {
    String client = "203.0.113.70";
    for (int i = 0; i < PER_MINUTE; i++) {
      assertThat(sign(PROXY, client).statusCode()).isEqualTo(200);
    }
    for (String left :
        List.of(
            "garbage",
            "unknown",
            "",
            "203.0.113.1:80",
            "fe80::1%eth0",
            "[2001:db8::1]",
            "198.51.100.1, ".repeat(10) + "198.51.100.2")) {
      assertThat(sign(PROXY, left + ", " + client).statusCode()).as(left).isEqualTo(429);
    }
    assertThat(sign(PROXY, client + ":51234").statusCode()).isEqualTo(429);
    assertThat(db.rateLimitBucketKeys()).hasSize(1);

    // O proxy que escreve a porta não junta os clientes dele num balde só.
    assertThat(sign(PROXY, "198.51.100.77:51234").statusCode()).isEqualTo(200);
    assertThat(sign(PROXY, "[2001:db8:1:2::1]:51234").statusCode()).isEqualTo(200);
    assertThat(db.rateLimitBucketKeys()).hasSize(3);
  }

  @Test
  void addressesOfTheSameSixtyFourBitNetworkShareTheBucket() {
    Set<Integer> statuses = new HashSet<>();
    for (int i = 0; i < 200; i++) {
      HttpResponse<String> response = sign("2001:db8:1:2::" + Integer.toHexString(i + 1), null);
      statuses.add(response.statusCode());
      assertThat(response.statusCode())
          .as("request %d", i + 1)
          .isEqualTo(i < PER_MINUTE ? 200 : 429);
    }
    assertThat(statuses).containsExactlyInAnyOrder(200, 429);

    assertThat(sign("2001:db8:1:3::1", null).statusCode()).isEqualTo(200);
    assertThat(sign("203.0.113.7", null).statusCode()).isEqualTo(200);
    assertThat(sign("203.0.113.8", null).statusCode()).isEqualTo(200);
  }

  @Test
  void staticResourceDoesNotConsume() {
    for (int i = 0; i < PER_MINUTE * 3; i++) {
      HttpResponse<String> asset =
          http.send(
              "GET",
              "/test/public/asset.txt",
              Map.of(RemoteAddressFromTheTest.HEADER, "203.0.113.7"),
              null);
      assertThat(asset.statusCode()).isEqualTo(200);
    }
    assertThat(db.rateLimitBucketKeys()).isEmpty();
    assertThat(sign("203.0.113.7", null).statusCode()).isEqualTo(200);
  }

  /** A linha do balde é um resumo de 32 bytes, sem o endereço. */
  @Test
  void addressIsNotInTheKeyOfTheBucket() {
    sign("203.0.113.7", null);

    List<byte[]> keys = db.rateLimitBucketKeys();

    assertThat(keys).hasSize(1);
    assertThat(keys.getFirst()).hasSize(32);
    assertThat(new String(keys.getFirst(), StandardCharsets.ISO_8859_1))
        .doesNotContain("203.0.113.7", "cb007107", "Ë\u0000q\u0007");
  }

  private HttpResponse<String> sign(@Nullable String connection, @Nullable String forwardedFor) {
    Map<String, String> headers = new HashMap<>();
    if (connection != null) {
      headers.put(RemoteAddressFromTheTest.HEADER, connection);
    }
    if (forwardedFor != null) {
      headers.put("X-Forwarded-For", forwardedFor);
    }
    return http.send("POST", PublicRouteTestController.SIGN, headers, null);
  }

  private static String documentationAddress(int i) {
    return i % 2 == 0
        ? "198.51.100." + (i / 2 % 250 + 1)
        : "2001:db8:" + Integer.toHexString(i + 1) + "::1";
  }
}
