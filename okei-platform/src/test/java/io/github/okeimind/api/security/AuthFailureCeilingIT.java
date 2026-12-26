package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.CredentialFixtures.Credential;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/**
 * Teto de baldes de {@code key_id} na tabela, com o teto em 5: quem inventa {@code key_id} cria no
 * máximo 5 linhas da classe, e as falhas seguintes dividem um balde de transbordo, com 429 depois
 * da 30ª. Quem já tinha balde continua no seu, a credencial correta não percebe nada, e as linhas
 * vencidas saem quando falta lugar. O limite por endereço fica alto, para só o do {@code key_id}
 * decidir, e os tempos do limitador, em 5 s: no prazo de produção, uma parada da máquina levaria a
 * chave inventada ao balde local, que não passa pelo teto da tabela.
 */
@TestPropertySource(
    properties = {
      "okei.ratelimit.auth-failures.per-ip.per-minute=100000",
      "okei.ratelimit.auth-failures.per-key-id.max-buckets=5",
      "okei.api.rate-limit.lock-timeout=5s",
      "okei.api.rate-limit.statement-timeout=5s",
      "okei.api.rate-limit.socket-timeout=10s",
      "okei.api.rate-limit.store-timeout=5s"
    })
class AuthFailureCeilingIT extends ApiTestBase {

  private static final String PATH = "/v1/test/baits";
  private static final int CEILING = 5;
  private static final int PER_MINUTE = 30;

  /** O balde do endereço da conexão e o de transbordo, fora do teto. */
  private static final int OTHER_ROWS = 2;

  @Test
  void inventedKeyIdsNeverPassTheCeilingAndShareTheOverflow() {
    // A contagem do teto, que outro teste deixou, tem mais de um segundo.
    clock.advance(Duration.ofMinutes(2));
    Credential victim = f.x1Key;
    assertThat(failure(victim.keyId())).isEqualTo(401);

    for (int i = 0; i < CEILING - 1 + PER_MINUTE; i++) {
      assertThat(http.get(PATH, AuthFailureThrottleIT.invented()).statusCode())
          .as("invented %d", i + 1)
          .isEqualTo(401);
    }
    for (int i = 0; i < 100; i++) {
      HttpResponse<String> refused = http.get(PATH, AuthFailureThrottleIT.invented());
      assertThat(refused.statusCode()).isEqualTo(429);
      assertThat(refused.headers().firstValue("Retry-After")).contains("2");
      if (i % 25 == 0) {
        clock.advance(Duration.ofMillis(1));
      }
    }
    assertThat(db.rateLimitBucketKeys()).hasSize(CEILING + OTHER_ROWS);

    // Quem já tinha balde gasta do seu: faltam 29 falhas para o 429.
    for (int i = 0; i < PER_MINUTE - 1; i++) {
      assertThat(failure(victim.keyId())).as("known %d", i + 2).isEqualTo(401);
    }
    assertThat(failure(victim.keyId())).isEqualTo(429);
    assertThat(http.get(PATH, bearer(victim)).statusCode()).isEqualTo(200);

    // Um minuto depois as linhas venceram, saem e abrem lugar.
    Set<List<Byte>> before = keys();
    clock.advance(Duration.ofMinutes(2));
    for (int i = 0; i < CEILING; i++) {
      assertThat(http.get(PATH, AuthFailureThrottleIT.invented()).statusCode()).isEqualTo(401);
    }
    Set<List<Byte>> created = keys();
    created.removeAll(before);
    assertThat(created).hasSize(CEILING);
    // Mais o balde da credencial correta.
    assertThat(db.rateLimitBucketKeys()).hasSize(CEILING + OTHER_ROWS + 1);
  }

  private int failure(String keyId) {
    return http.get(PATH, AuthFailureThrottleIT.wrongSecret(keyId)).statusCode();
  }

  private Set<List<Byte>> keys() {
    return db.rateLimitBucketKeys().stream()
        .map(key -> IntStream.range(0, key.length).mapToObj(i -> key[i]).toList())
        .collect(Collectors.toCollection(HashSet::new));
  }
}
