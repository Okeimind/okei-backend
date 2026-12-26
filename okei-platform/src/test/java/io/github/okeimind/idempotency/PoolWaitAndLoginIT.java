package io.github.okeimind.idempotency;

import static io.github.okeimind.idempotency.IdempotencyTestDatabase.bearer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.testing.FrozenContainers;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * O {@code api} com o banco congelado, por HTTP real e com os prazos de produção: o limitador
 * decide pelo balde local, a requisição que tem a conexão volta no prazo de resposta, e a que
 * espera uma volta no da espera. As duas recebem 503 com {@code Retry-After}. Com o banco de volta,
 * a mesma aplicação atende sem reiniciar.
 */
@DirtiesContext
class PoolWaitAndLoginIT extends IdempotencyTestBase {

  /** A espera de 2 s e a resposta de 15 s, com o limitador e a folga da máquina. */
  private static final Duration WORST_ANSWER = Duration.ofSeconds(19);

  /** A espera de 2 s, com o limitador e a folga. A resposta de 15 s não cabe aqui. */
  private static final Duration WAIT_ANSWER = Duration.ofSeconds(8);

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    IdempotencyTestDatabase.register(registry, 1, 8);
  }

  @Test
  void requestsGet503WithinTheTimeoutsAndTheProcessRecovers() throws Exception {
    // A credencial fica no cache, e as conexões dos dois pools, abertas.
    assertThat(create("before").statusCode()).isEqualTo(201);
    List<Duration> elapsed = new ArrayList<>();

    try (FrozenContainers frozen = FrozenContainers.freeze(db.database().container())) {
      List<CompletableFuture<Duration>> requests = new ArrayList<>();
      for (int i = 0; i < 3; i++) {
        requests.add(unavailable("frozen-" + i));
      }
      for (CompletableFuture<Duration> request : requests) {
        elapsed.add(request.get(25, TimeUnit.SECONDS));
      }
    }

    assertThat(elapsed).allSatisfy(time -> assertThat(time).isLessThan(WORST_ANSWER));
    assertThat(elapsed.stream().filter(time -> time.compareTo(WAIT_ANSWER) < 0).count())
        .as("requisições sem conexão, que só esperam: %s", elapsed)
        .isGreaterThanOrEqualTo(2);

    HttpResponse<String> after = create("after");
    for (int i = 0; i < 10 && after.statusCode() == 503; i++) {
      TimeUnit.SECONDS.sleep(1);
      after = create("after");
    }
    assertThat(after.statusCode()).isEqualTo(201);
  }

  /**
   * O banco para com a requisição no meio da transação, já com o contexto aberto e o negócio
   * gravado: a gravação da chave de idempotência espera o prazo de resposta inteiro e vira 503.
   */
  @Test
  void requestFrozenInsideItsTransactionGets503AfterTheAnswerTimeout() throws Exception {
    TestHolds.Hold hold = holds.arm("frozen-inside");
    CompletableFuture<HttpResponse<String>> request =
        sendAsync(
            "POST",
            WIDGETS,
            headers(
                bearer(db.x1Key),
                KEY,
                UUID.randomUUID().toString(),
                TestHolds.HEADER,
                "frozen-inside"),
            widget("frozen-inside"));
    hold.awaitEntered();

    try (FrozenContainers frozen = FrozenContainers.freeze(db.database().container())) {
      long released = System.nanoTime();
      hold.release();
      HttpResponse<String> response = request.get(25, TimeUnit.SECONDS);

      assertThat(Duration.ofNanos(System.nanoTime() - released))
          .isBetween(Duration.ofMillis(14_500), WORST_ANSWER);
      assertThat(response.statusCode()).isEqualTo(503);
      assertThat(code(response)).isEqualTo("service_unavailable");
      assertThat(response.headers().firstValue("Retry-After")).contains("1");
    }
  }

  private CompletableFuture<Duration> unavailable(String label) {
    long sent = System.nanoTime();
    return sendAsync(
            "POST",
            WIDGETS,
            headers(bearer(db.x1Key), KEY, UUID.randomUUID().toString()),
            widget(label))
        .thenApply(response -> {
          assertThat(response.statusCode()).isEqualTo(503);
          assertThat(code(response)).isEqualTo("service_unavailable");
          assertThat(response.headers().firstValue("Retry-After")).contains("1");
          return Duration.ofNanos(System.nanoTime() - sent);
        });
  }

  private HttpResponse<String> create(String label) {
    return post(
        WIDGETS, headers(bearer(db.x1Key), KEY, UUID.randomUUID().toString()), widget(label));
  }
}
