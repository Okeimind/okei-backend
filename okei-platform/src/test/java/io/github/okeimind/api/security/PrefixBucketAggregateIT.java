package io.github.okeimind.api.security;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.TestRoutesSecurity;
import io.github.okeimind.api.ratelimit.PublicRouteTestController;
import io.github.okeimind.api.security.RateLimitIT.RemoteAddressFromTheTest;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

/**
 * O bloco cheio de redes com linha, pelo servidor real, com o banco e com o fator padrão: cem redes
 * que usam a cota inteira em assinar dividem 1.920 por minuto, e não somam 3.000.
 */
@Import({RemoteAddressFromTheTest.class, TestRoutesSecurity.class, PublicRouteTestController.class})
@TestPropertySource(properties = "okei.api.rate-limit.lock-timeout=5s")
class PrefixBucketAggregateIT extends ApiTestBase {

  private static final int NETWORKS = 100;
  private static final int SIGN_PER_MINUTE = 30;
  private static final int BLOCK_PER_MINUTE = 1_920;

  @Test
  void networksWithRowsShareTheQuotaOfTheBlockInEveryMinute() {
    clock.advance(Duration.ofMinutes(2));
    for (int minute = 0; minute < 2; minute++) {
      int served = 0;
      // Uma requisição de cada rede por volta: todas têm linha desde a primeira.
      for (int i = 0; i < NETWORKS * SIGN_PER_MINUTE; i++) {
        served += sign("2001:db8:a77a:" + Integer.toHexString(1 + i % NETWORKS) + "::1") ? 1 : 0;
      }

      assertThat(served).as("minute %d", minute + 1).isEqualTo(BLOCK_PER_MINUTE);
      assertThat(db.rateLimitBucketKeys()).hasSize(NETWORKS + minute);
      assertThat(sign("2001:db8:b22b:1::1")).as("another block").isTrue();
      clock.advance(Duration.ofMinutes(1));
    }
  }

  private boolean sign(String address) {
    int status =
        http.send(
                "POST",
                PublicRouteTestController.SIGN,
                Map.of(RemoteAddressFromTheTest.HEADER, address),
                null)
            .statusCode();
    assertThat(status).isIn(200, 429);
    return status == 200;
  }
}
