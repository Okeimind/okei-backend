package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.ops.CapturedLogs;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * O ataque por muitas redes de 64 bits de um bloco, em cada classe por endereço: o bloco de quem
 * ataca recebe 429 quando o balde dele acaba, com linha ou sem linha, e quem chega de outro bloco
 * ou em IPv4 é atendido durante o ataque.
 */
class PrefixBucketAttackIT extends PrefixBucketTestBase {

  private static final String ATTACKER = "2001:db8:a77a";
  private static final String VISITOR = "2001:db8:b22b";
  private static final int VISITS = 300;

  @ParameterizedTest
  @EnumSource
  void theAttackSpendsOnlyTheBucketOfItsBlock(Route route) {
    String known = "2001:db8:c33c:1::1";
    assertThat(served(route, known)).isTrue();

    // As quatro primeiras redes ocupam o que resta do teto, e também gastam do bloco.
    assertThat(served(route, ATTACKER, route.attack())).isEqualTo(route.blockQuota());
    assertThat(db.rateLimitBucketKeys()).hasSize(CEILING);
    HttpResponse<String> refused = send(route, network(ATTACKER, route.attack()));
    assertThat(refused.statusCode()).isEqualTo(429);
    assertThat(refused.headers().firstValue("Retry-After")).contains("1");
    assertThat(served(route, network(ATTACKER, 0))).as("a network with a row").isFalse();

    // Uma rede nova de outro bloco, sem linha, tem a cota da classe, e o ataque não tira nada dela.
    int served = 0;
    for (int i = 0; i < VISITS; i++) {
      served += served(route, network(VISITOR, 0)) ? 1 : 0;
    }
    assertThat(served).isEqualTo(route.perMinute);
    HttpResponse<String> visitor = send(route, network(VISITOR, 0));
    assertThat(visitor.statusCode()).isEqualTo(429);
    assertThat(visitor.headers().firstValue("Retry-After")).contains("" + 60 / route.perMinute);
    assertThat(served(route, network(VISITOR, 1))).as("its neighbor").isTrue();

    // Trezentos IPv4 novos, uma requisição de cada.
    for (int i = 0; i < VISITS; i++) {
      assertThat(served(route, ipv4(i))).as("IPv4 %d", i + 1).isTrue();
    }
    assertThat(db.rateLimitBucketKeys()).hasSize(CEILING + VISITS);

    // Um deles passa da cota da classe: 429 do próprio balde, com a espera de uma ficha da classe.
    for (int i = 1; i < route.perMinute; i++) {
      assertThat(served(route, ipv4(0))).as("the same IPv4 %d", i + 1).isTrue();
    }
    HttpResponse<String> ownBucket = send(route, ipv4(0));
    assertThat(ownBucket.statusCode()).isEqualTo(429);
    assertThat(ownBucket.headers().firstValue("Retry-After")).contains("" + 60 / route.perMinute);
    assertThat(served(route, ipv4(1))).isTrue();

    // Quem já tinha linha gasta o que resta do balde dela.
    for (int i = 1; i < route.perMinute; i++) {
      assertThat(served(route, known)).as("known %d", i + 1).isTrue();
    }
    assertThat(served(route, known)).isFalse();

    // A credencial correta passa também de dentro do bloco esgotado.
    assertThat(served(route, network(ATTACKER, route.attack()))).isFalse();
    HttpResponse<String> authenticated =
        http.send(
            "GET",
            "/v1/test/baits",
            Map.of(
                "X-Forwarded-For",
                network(ATTACKER, route.attack()),
                "Authorization",
                bearer(f.x1Key)),
            null);
    assertThat(authenticated.statusCode()).isEqualTo(200);
  }

  private static String ipv4(int i) {
    return (i < 250 ? "198.51.100." : "203.0.113.") + (1 + i % 250);
  }

  /** O ataque a uma classe não gasta o balde do mesmo bloco em outra. */
  @ParameterizedTest
  @EnumSource
  void theAttackOnAClassLeavesTheBlockOpenInTheOthers(Route attacked) {
    served(attacked, ATTACKER, attacked.blockQuota() + 1);
    assertThat(served(attacked, network(ATTACKER, 0))).isFalse();

    for (Route other : Route.values()) {
      if (other != attacked) {
        assertThat(served(other, ATTACKER, VISITS)).as(other.name()).isEqualTo(VISITS);
      }
    }
  }

  @Test
  void nothingWrittenDuringTheAttackTellsTheAddress() {
    List<String> lines;
    try (CapturedLogs captured = CapturedLogs.start()) {
      for (Route route : Route.values()) {
        served(route, ATTACKER, CEILING + route.blockQuota() + 1);
        HttpResponse<String> refused = send(route, network(ATTACKER, 0x7f0f));
        assertThat(refused.statusCode()).isEqualTo(429);
        assertThat(refused.body() + refused.headers().map()).doesNotContain("db8:a77a", "0db8a77a");
      }
      lines = captured.lines();
    }

    assertThat(lines).noneMatch(line -> line.contains("db8:a77a") || line.contains("0db8a77a"));
  }
}
