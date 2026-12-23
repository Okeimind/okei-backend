package io.github.okeimind.idempotency;

import static io.github.okeimind.idempotency.IdempotencyTestDatabase.bearer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.ratelimit.RateLimitHeaders;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * O limite por credencial roda antes de qualquer trabalho de negócio, com o filtro de idempotência
 * presente: o {@code POST} com {@code Idempotency-Key} que recebe 429 não chama o serviço, não
 * grava registro de idempotência, não pega trava consultiva e não abre contexto de tenant; o pool
 * do negócio não recebe nenhum comando da requisição, porque o balde vai pelo pool do limitador.
 * Depois do reabastecimento, a mesma chave cria o recurso uma vez.
 */
class RateLimitIdempotencyIT extends IdempotencyTestBase {

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    IdempotencyTestDatabase.register(registry, 1, 4);
  }

  @Test
  void limitedPostOpensNoBusinessTransactionAndRecordsNoKey() {
    String authorization = bearer(db.x1Key);
    for (int i = 0; i < 100; i++) {
      assertThat(
              send("GET", "/v1/test/idempotency/not-a-route", headers(authorization), null)
                  .statusCode())
          .isEqualTo(404);
    }
    int calls = IdempotencyTestController.BUSINESS_CALLS.get();
    String key = "limited-" + UUID.randomUUID();
    recording().clear();

    HttpResponse<String> refused =
        post(WIDGETS, headers(authorization, KEY, key), widget("limited"));

    assertThat(refused.statusCode()).isEqualTo(429);
    assertThat(refused.headers().firstValue("Retry-After")).contains("1");
    assertThat(refused.headers().firstValue(RateLimitHeaders.REMAINING)).contains("0");
    assertThat(refused.body()).contains("\"code\":\"rate_limited\"").doesNotContain(key);
    assertThat(IdempotencyTestController.BUSINESS_CALLS.get()).isEqualTo(calls);
    assertThat(db.recordCount()).isZero();
    assertThat(db.widgetsLabeled("limited")).isEmpty();
    // O limitador usa o pool dele: no pool do negócio, nada além da credencial, se o cache expirou.
    assertThat(recording().statements())
        .allMatch(sql -> sql.contains("resolve_credential"))
        .noneMatch(sql -> sql.contains("idempotency_record"))
        .noneMatch(sql -> sql.contains("advisory"))
        .noneMatch(sql -> sql.contains("open_tenant_context"))
        .noneMatch(sql -> sql.contains("idem_test"));

    clock.advance(java.time.Duration.ofMillis(100));
    HttpResponse<String> created =
        post(WIDGETS, headers(authorization, KEY, key), widget("limited"));

    assertThat(created.statusCode()).isEqualTo(201);
    assertThat(db.widgetsLabeled("limited")).hasSize(1);
    assertThat(db.recordCount()).isEqualTo(1);
  }
}
