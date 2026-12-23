package io.github.okeimind.idempotency;

import static io.github.okeimind.idempotency.IdempotencyTestDatabase.bearer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.ops.logging.LogTestData;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Concorrência da idempotência por HTTP real: a primeira requisição fica retida dentro da transação
 * por uma trava de teste, e as outras chegam enquanto ela segura a trava consultiva. Sem {@code
 * sleep}: a ordem vem das travas de teste e de uma barreira.
 */
class IdempotencyConcurrencyIT extends IdempotencyTestBase {

  private static final Logger LOG = LoggerFactory.getLogger(IdempotencyConcurrencyIT.class);

  private static final int ROUNDS = 20;
  private static final int REQUESTS_PER_ROUND = 16;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    IdempotencyTestDatabase.register(registry, 24, 40);
  }

  @Test
  void fourSimultaneousPostsCreateOneResourceAndTheOthersGetARepeatable409() throws Exception {
    String key = "segredo-" + LogTestData.credentialSecret();
    TestHolds.Hold hold = holds.arm("four");
    List<String> lines;
    List<HttpResponse<String>> conflicts = new ArrayList<>();
    HttpResponse<String> first;
    try (CapturedLogs captured = CapturedLogs.start()) {
      CompletableFuture<HttpResponse<String>> held =
          sendAsync(
              "POST",
              WIDGETS,
              headers(bearer(db.x1Key), KEY, key, TestHolds.HEADER, "four"),
              widget("four"));
      hold.awaitEntered();
      long started = System.nanoTime();
      for (int i = 0; i < 3; i++) {
        conflicts.add(post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("four")));
      }
      LOG.atInfo()
          .addKeyValue("elapsed_ms", (System.nanoTime() - started) / 1_000_000)
          .log("conflicts answered while the first request was held");
      hold.release();
      first = held.get(20, TimeUnit.SECONDS);
      lines = captured.lines();
    }

    assertThat(first.statusCode()).isEqualTo(201);
    for (HttpResponse<String> conflict : conflicts) {
      assertThat(conflict.statusCode()).isEqualTo(409);
      assertThat(conflict.headers().firstValue("Retry-After")).contains("1");
      assertThat(code(conflict)).isEqualTo("idempotency_key_in_use");
      assertThat(json(conflict).path("request_id").asString())
          .isEqualTo(conflict.headers().firstValue("X-Request-Id").orElseThrow());
      assertThat(json(conflict).propertyNames()).containsExactlyInAnyOrder("error", "request_id");
      assertThat(json(conflict).path("error").path("fields").isEmpty()).isTrue();
      assertThat(conflict.body()).doesNotContain(key).doesNotContain("four");
    }
    for (int i = 0; i < 3; i++) {
      HttpResponse<String> retry =
          post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("four"));
      assertThat(retry.statusCode()).isEqualTo(201);
      assertThat(id(retry)).isEqualTo(id(first));
    }
    assertThat(db.widgetsLabeled("four")).containsExactly(id(first));
    assertThat(lines).noneMatch(line -> line.contains(key));
    assertThat(db.advisoryLocks()).isEmpty();
  }

  @Test
  void twentyRoundsOfSixteenRequestsNeverCreateMoreThanOneResourcePerKey() throws Exception {
    ExecutorService executor = Executors.newFixedThreadPool(REQUESTS_PER_ROUND);
    try {
      for (int round = 0; round < ROUNDS; round++) {
        // Cada rodada gasta 17 fichas da mesma credencial, sem o relógio andar.
        db.clearRateLimitBuckets();
        String key = "round-" + round + "-" + UUID.randomUUID();
        String label = "round-" + round;
        CyclicBarrier start = new CyclicBarrier(REQUESTS_PER_ROUND);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        for (int i = 0; i < REQUESTS_PER_ROUND; i++) {
          futures.add(
              executor.submit(() -> {
                start.await(20, TimeUnit.SECONDS);
                return post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget(label));
              }));
        }
        Set<String> ids = new HashSet<>();
        Map<Integer, Integer> statuses = new LinkedHashMap<>();
        for (Future<HttpResponse<String>> future : futures) {
          HttpResponse<String> response = future.get(30, TimeUnit.SECONDS);
          statuses.merge(response.statusCode(), 1, Integer::sum);
          if (response.statusCode() == 201) {
            ids.add(id(response));
          } else {
            assertThat(response.statusCode()).as("round %d", round).isEqualTo(409);
            assertThat(code(response)).isEqualTo("idempotency_key_in_use");
          }
        }
        List<String> created = db.widgetsLabeled(label);
        assertThat(created).as("round %d %s", round, statuses).hasSize(1);
        assertThat(ids).as("round %d", round).containsExactlyElementsOf(created);
        HttpResponse<String> retry =
            post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget(label));
        assertThat(id(retry)).isEqualTo(created.getFirst());
      }
    } finally {
      executor.shutdownNow();
    }
    assertThat(db.advisoryLocks()).isEmpty();
  }

  @Test
  void sameKeyOfAnotherTenantRouteOrMethodDoesNotWaitNorCollide() throws Exception {
    String key = "shared-" + UUID.randomUUID();
    String body = widget("shared");
    TestHolds.Hold hold = holds.arm("shared");
    CompletableFuture<HttpResponse<String>> held =
        sendAsync(
            "POST",
            WIDGETS + "?account_id=" + db.x1,
            headers(bearer(db.xOrgKey), KEY, key, TestHolds.HEADER, "shared"),
            body);
    hold.awaitEntered();

    Map<String, HttpResponse<String>> others = new LinkedHashMap<>();
    others.put("conta X1", post(WIDGETS, headers(bearer(db.x1Key), KEY, key), body));
    others.put("conta irmã X2", post(WIDGETS, headers(bearer(db.x2Key), KEY, key), body));
    others.put("outra organização", post(WIDGETS, headers(bearer(db.y1Key), KEY, key), body));
    others.put(
        "organização no sandbox",
        post(
            WIDGETS + "?account_id=" + db.x3Sandbox,
            headers(bearer(db.xOrgSandboxKey), KEY, key),
            body));
    others.put("conta no sandbox", post(WIDGETS, headers(bearer(db.x3SandboxKey), KEY, key), body));
    others.put(
        "outra rota",
        post(OTHER_WIDGETS + "?account_id=" + db.x1, headers(bearer(db.xOrgKey), KEY, key), body));
    others.put(
        "outro método",
        send(
            "PUT",
            WIDGETS + "/any-method?account_id=" + db.x1,
            headers(bearer(db.xOrgKey), KEY, key),
            null));

    hold.release();
    HttpResponse<String> first = held.get(20, TimeUnit.SECONDS);
    assertThat(first.statusCode()).isEqualTo(201);
    Set<String> ids = new HashSet<>();
    ids.add(id(first));
    others.forEach((name, response) -> {
      assertThat(response.statusCode()).as(name).isEqualTo(201);
      assertThat(response.body()).as(name).doesNotContain(id(first));
      assertThat(ids.add(id(response))).as(name).isTrue();
    });
    assertThat(db.recordCount()).isEqualTo(7);
  }

  @Test
  void lockCollisionBetweenTwoKeysOnlyYieldsARepeatable409() throws Exception {
    lockKeys.use(SwitchableLockKeys.Mode.COLLIDING);
    TestHolds.Hold hold = holds.arm("collide");
    CompletableFuture<HttpResponse<String>> held =
        sendAsync(
            "POST",
            WIDGETS,
            headers(bearer(db.x1Key), KEY, "k-one", TestHolds.HEADER, "collide"),
            widget("one"));
    hold.awaitEntered();
    HttpResponse<String> blocked =
        post(WIDGETS, headers(bearer(db.x1Key), KEY, "k-two"), widget("two"));
    hold.release();
    HttpResponse<String> one = held.get(20, TimeUnit.SECONDS);
    HttpResponse<String> two =
        post(WIDGETS, headers(bearer(db.x1Key), KEY, "k-two"), widget("two"));
    HttpResponse<String> oneAgain =
        post(WIDGETS, headers(bearer(db.x1Key), KEY, "k-one"), widget("one"));

    assertThat(blocked.statusCode()).isEqualTo(409);
    assertThat(code(blocked)).isEqualTo("idempotency_key_in_use");
    assertThat(two.statusCode()).isEqualTo(201);
    assertThat(id(two)).isNotEqualTo(id(one));
    assertThat(json(two).path("label").asString()).isEqualTo("two");
    assertThat(id(oneAgain)).isEqualTo(id(one));
    assertThat(db.widgetIds(db.x1)).hasSize(2);
  }

  @Test
  void withoutTheLockTheUniqueIndexAnswers409AndLeavesNoSecondResource() throws Exception {
    lockKeys.use(SwitchableLockKeys.Mode.NO_LOCK);
    String key = "nolock-" + UUID.randomUUID();
    TestHolds.Hold hold = holds.arm("nolock");
    CompletableFuture<HttpResponse<String>> held =
        sendAsync(
            "POST",
            WIDGETS,
            headers(bearer(db.x1Key), KEY, key, TestHolds.HEADER, "nolock"),
            widget("nolock"));
    hold.awaitEntered();
    HttpResponse<String> second =
        post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("nolock"));
    hold.release();
    HttpResponse<String> first = held.get(20, TimeUnit.SECONDS);

    assertThat(second.statusCode()).isEqualTo(201);
    assertThat(first.statusCode()).isEqualTo(409);
    assertThat(code(first)).isEqualTo("idempotency_key_in_use");
    assertThat(db.widgetsLabeled("nolock")).containsExactly(id(second));
    HttpResponse<String> retry =
        post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("nolock"));
    assertThat(id(retry)).isEqualTo(id(second));
  }

  @Test
  void withoutTheLockADifferentBodyLosingTheRaceGets422AndLeavesNothing() throws Exception {
    lockKeys.use(SwitchableLockKeys.Mode.NO_LOCK);
    String key = "nolock-body-" + UUID.randomUUID();
    TestHolds.Hold hold = holds.arm("nolock-body");
    CompletableFuture<HttpResponse<String>> held =
        sendAsync(
            "POST",
            WIDGETS,
            headers(bearer(db.x1Key), KEY, key, TestHolds.HEADER, "nolock-body"),
            widget("loser"));
    hold.awaitEntered();
    HttpResponse<String> winner =
        post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("winner"));
    hold.release();
    HttpResponse<String> loser = held.get(20, TimeUnit.SECONDS);

    assertThat(winner.statusCode()).isEqualTo(201);
    assertThat(loser.statusCode()).isEqualTo(422);
    assertThat(code(loser)).isEqualTo("idempotency_key_reused");
    assertThat(db.widgetsLabeled("loser")).isEmpty();
  }
}
