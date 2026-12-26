package io.github.okeimind.api.security;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.http.HttpResponse;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * No papel {@code api}, com o servidor real e o banco, as cinco classes por endereço decidem pelo
 * balde do bloco, a credencial e o {@code key_id} nunca, e o health segue UP. Que os outros papéis
 * sobem sem o limitador fica com o {@code ProfilesHealthTest}.
 */
class PrefixBucketRolesIT extends PrefixBucketTestBase {

  @Autowired MeterRegistry meters;

  @Test
  void onlyTheClassesByAddressDecideByTheBlockAndTheHealthStaysUp() {
    Map<String, Double> before = byBlock();
    for (Route route : Route.values()) {
      served(route, "2001:db8:1", CEILING + 3);
    }
    // Falhas com key_id, de uma rede com linha e de uma nova, e a credencial correta.
    for (int i = 0; i < 10; i++) {
      failWithKeyId(network("2001:db8:1", i % 2 == 0 ? 0 : 9));
    }
    assertThat(http.get("/v1/test/baits", ApiFixtures.bearer(f.x1Key)).statusCode()).isEqualTo(200);

    Map<String, Double> after = byBlock();
    after.replaceAll((bucket, count) -> count - before.getOrDefault(bucket, 0.0));
    Map<String, Double> expected =
        Arrays.stream(Route.values())
            .collect(Collectors.toMap(route -> route.bucket, route -> 3.0));
    expected.put(Route.FAILURE.bucket, 3.0 + 5);
    assertThat(after).isEqualTo(expected);

    HttpResponse<String> health = http.get("/actuator/health", null);
    assertThat(health.statusCode()).isEqualTo(200);
    assertThat(health.body()).contains("\"status\":\"UP\"");
  }

  private void failWithKeyId(String client) {
    HttpResponse<String> failure =
        http.send(
            "GET",
            "/v1/test/baits",
            Map.of("X-Forwarded-For", client, "Authorization", AuthFailureThrottleIT.invented()),
            null);
    assertThat(failure.statusCode()).isEqualTo(401);
  }

  /** Decisões pelo balde do bloco, por classe. */
  private Map<String, Double> byBlock() {
    Map<String, Double> counts = new HashMap<>();
    for (Counter counter :
        meters.find("okei.ratelimit.decision").tag("result", "prefix_bucket").counters()) {
      counts.put(String.valueOf(counter.getId().getTag("bucket")), counter.count());
    }
    return counts;
  }
}
