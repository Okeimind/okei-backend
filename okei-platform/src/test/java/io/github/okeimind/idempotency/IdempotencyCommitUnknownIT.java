package io.github.okeimind.idempotency;

import static io.github.okeimind.idempotency.IdempotencyTestDatabase.bearer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.testing.CommitFreezingProxy;
import io.github.okeimind.testing.CommitFreezingProxy.Commit;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * O {@code COMMIT} de um {@code POST} sem resposta do banco: o cliente recebe 503, não sabe se o
 * recurso existe e repete com a mesma chave. Com o comando entregue ou perdido, sobra um recurso.
 * Os prazos do pool são os de produção.
 */
@DirtiesContext
class IdempotencyCommitUnknownIT extends IdempotencyTestBase {

  private static CommitFreezingProxy proxy;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) throws IOException {
    IdempotencyTestDatabase.register(registry, 4, 8);
    PostgreSQLContainer container = IdempotencyTestDatabase.get().database().container();
    proxy =
        new CommitFreezingProxy(
            container.getHost(), container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT));
    registry.add("spring.datasource.url", () -> proxy.jdbcUrl(container.getDatabaseName()));
  }

  @AfterAll
  static void closeTheProxy() throws IOException {
    proxy.close();
  }

  @ParameterizedTest
  @EnumSource(Commit.class)
  void repetitionAfterTheUnknownCommitLeavesOneResource(Commit commit) throws Exception {
    String key = UUID.randomUUID().toString();
    String label = "unknown-" + commit;
    TestHolds.Hold hold = holds.arm(label);
    CompletableFuture<HttpResponse<String>> held =
        sendAsync(
            "POST",
            WIDGETS,
            headers(bearer(db.x1Key), KEY, key, TestHolds.HEADER, label),
            widget(label));
    // Dentro da transação de negócio, o limitador já confirmou a dele.
    hold.awaitEntered();
    proxy.freezeNext(commit);
    long released = System.nanoTime();
    hold.release();

    HttpResponse<String> unknown = held.get(20, TimeUnit.SECONDS);

    assertThat(Duration.ofNanos(System.nanoTime() - released)).isLessThan(Duration.ofSeconds(18));
    assertThat(proxy.awaitFrozen(1)).isTrue();
    assertThat(unknown.statusCode()).isEqualTo(503);
    assertThat(code(unknown)).isEqualTo("service_unavailable");
    assertThat(unknown.headers().firstValue("Retry-After")).contains("1");
    assertThat(db.widgetsLabeled(label)).hasSize(commit == Commit.DELIVERED ? 1 : 0);

    HttpResponse<String> again = repeat(key, label);

    assertThat(again.statusCode()).isEqualTo(201);
    assertThat(db.widgetsLabeled(label)).containsExactly(id(again));
    assertThat(db.recordCount()).isEqualTo(1);
  }

  /** O servidor pode levar um instante para soltar a trava da sessão que caiu. */
  private HttpResponse<String> repeat(String key, String label) throws InterruptedException {
    HttpResponse<String> response = null;
    for (int attempt = 0; attempt < 10; attempt++) {
      response = post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget(label));
      if (response.statusCode() != 409) {
        return response;
      }
      TimeUnit.SECONDS.sleep(1);
    }
    return response;
  }

  /** Sem congelar nada, o proxy não muda a resposta. */
  @Test
  void requestThroughTheProxyWorks() {
    HttpResponse<String> created =
        post(
            WIDGETS, headers(bearer(db.x1Key), KEY, UUID.randomUUID().toString()), widget("plain"));
    assertThat(created.statusCode()).isEqualTo(201);
    assertThat(db.widgetsLabeled("plain")).containsExactly(id(created));
  }
}
