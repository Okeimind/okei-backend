package io.github.okeimind.idempotency;

import static io.github.okeimind.idempotency.IdempotencyTestDatabase.PRODUCTION;
import static io.github.okeimind.idempotency.IdempotencyTestDatabase.SANDBOX;
import static io.github.okeimind.idempotency.IdempotencyTestDatabase.bearer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.idempotency.internal.IdempotencyRecordRepository;
import io.github.okeimind.idempotency.internal.RecordKey;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.ops.logging.LogTestData;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Ataques à idempotência por HTTP real e por SQL direto como {@code app_api}, com um pool de uma
 * conexão: corpo, caminho e consulta diferentes com a mesma chave, segredo de exibição única na
 * repetição, recurso apagado ou invisível, falha depois da gravação do registro e no commit,
 * validade de 24 horas pelo relógio simulado, cabeçalho malformado, métodos sem idempotência, dono
 * vindo só do ator, {@code POST} sem chave, travas que sobram na conexão, escopo de API antes da
 * repetição, varredura do log e isolamento da tabela entre tenants.
 */
@org.springframework.context.annotation.Import(IdempotencyAttackIT.NoActorProbe.class)
class IdempotencyAttackIT extends IdempotencyTestBase {

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    IdempotencyTestDatabase.register(registry, 1, 4);
  }

  @Autowired NoActorProbe noActorProbe;

  // Repetição reconstruída

  @Test
  void repetitionReturnsTheSameIdAndStatusWithoutTheOneTimeSecret() {
    String key = newKey();
    HttpResponse<String> first = post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("a"));
    assertThat(first.statusCode()).isEqualTo(201);
    String secret = json(first).path("oneTimeSecret").asString();
    assertThat(secret).hasSize(64);

    HttpResponse<String> again = post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("a"));

    assertThat(again.statusCode()).isEqualTo(201);
    assertThat(id(again)).isEqualTo(id(first));
    assertThat(json(again).has("oneTimeSecret")).isFalse();
    assertThat(again.body()).doesNotContain(secret);
    assertThat(IdempotencyTestController.BUSINESS_CALLS.get()).isEqualTo(callsBefore + 1);
    assertThat(db.widgetIds(db.x1)).containsExactly(id(first));
    assertThat(db.recordsOf(id(first)))
        .containsExactly("account " + db.x1 + " " + db.x1 + " production 201");
    assertThat(tablesContaining(secret)).isEmpty();
  }

  @Test
  void personalDataInTheRequestOrResponseIsNotStoredInTheRecord() {
    String email = LogTestData.email();
    String cpf = LogTestData.cpf();
    String key = newKey();
    String body = "{\"label\": \"" + email + "\", \"note\": \"" + cpf + "\"}";
    HttpResponse<String> created = post(WIDGETS, headers(bearer(db.x1Key), KEY, key), body);
    assertThat(created.statusCode()).isEqualTo(201);

    assertThat(
            db.strings(
                "SELECT count(*) FROM public.idempotency_record r"
                    + " WHERE position(? in r::text) > 0 OR position(? in r::text) > 0"
                    + " OR position(? in r::text) > 0",
                email,
                cpf,
                key))
        .containsExactly("0");
    // O widget do teste guarda o rótulo; o registro guarda só hashes e a referência.
    assertThat(tablesContaining(cpf)).isEmpty();
    assertThat(tablesContaining(key)).isEmpty();
  }

  @Test
  void bodyWithAnotherFieldOrderAndSpacingRepeats() {
    String key = newKey();
    HttpResponse<String> first =
        post(WIDGETS, headers(bearer(db.x1Key), KEY, key), "{\"label\":\"b\",\"note\":\"n\"}");
    HttpResponse<String> again =
        post(
            WIDGETS,
            headers(bearer(db.x1Key), KEY, key),
            "{\n  \"note\" : \"n\" ,\t\"label\" :  \"b\"\n}");

    assertThat(again.statusCode()).isEqualTo(201);
    assertThat(id(again)).isEqualTo(id(first));
    assertThat(db.widgetIds(db.x1)).hasSize(1);
  }

  @Test
  void anExtraFieldOrAnotherValueIsRefusedAndCreatesNothing() {
    String key = newKey();
    post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("c"));

    HttpResponse<String> extra =
        post(WIDGETS, headers(bearer(db.x1Key), KEY, key), "{\"label\":\"c\",\"note\":\"x\"}");
    HttpResponse<String> other = post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("d"));

    for (HttpResponse<String> refused : List.of(extra, other)) {
      assertThat(refused.statusCode()).isEqualTo(422);
      assertThat(code(refused)).isEqualTo("idempotency_key_reused");
      assertThat(refused.body()).doesNotContain(key);
    }
    assertThat(db.widgetIds(db.x1)).hasSize(1);
    assertThat(db.recordCount()).isEqualTo(1);
  }

  @Test
  void sameKeyOnTheCancelOfAnotherResourceIsRefusedAndDoesNotCancelIt() {
    String a = id(post(WIDGETS, headers(bearer(db.x1Key)), widget("cancel-a")));
    String b = id(post(WIDGETS, headers(bearer(db.x1Key)), widget("cancel-b")));
    String key = newKey();

    HttpResponse<String> cancelA =
        post(WIDGETS + "/" + a + "/cancel", headers(bearer(db.x1Key), KEY, key), null);
    HttpResponse<String> cancelB =
        post(WIDGETS + "/" + b + "/cancel", headers(bearer(db.x1Key), KEY, key), null);

    assertThat(cancelA.statusCode()).isEqualTo(200);
    assertThat(cancelB.statusCode()).isEqualTo(422);
    assertThat(code(cancelB)).isEqualTo("idempotency_key_reused");
    assertThat(db.strings("SELECT canceled::text FROM idem_test.widget WHERE id = ?::uuid", b))
        .containsExactly("false");
    assertThat(db.strings("SELECT canceled::text FROM idem_test.widget WHERE id = ?::uuid", a))
        .containsExactly("true");
  }

  @Test
  void organizationKeyWithAnotherTargetAccountIsRefusedAndCreatesNothingThere() {
    String key = newKey();
    HttpResponse<String> forX1 =
        post(
            WIDGETS + "?account_id=" + db.x1,
            headers(bearer(db.xOrgKey), KEY, key),
            widget("on-behalf"));
    HttpResponse<String> forX2 =
        post(
            WIDGETS + "?account_id=" + db.x2,
            headers(bearer(db.xOrgKey), KEY, key),
            widget("on-behalf"));

    assertThat(forX1.statusCode()).isEqualTo(201);
    assertThat(forX2.statusCode()).isEqualTo(422);
    assertThat(code(forX2)).isEqualTo("idempotency_key_reused");
    assertThat(forX2.body()).doesNotContain(id(forX1));
    assertThat(db.widgetIds(db.x2)).isEmpty();
    assertThat(db.recordsOf(id(forX1)))
        .containsExactly("organization " + db.orgX + " " + db.x1 + " production 201");
  }

  /** A conta-alvo da consulta entra no hash: sem ela, o mesmo corpo é outro pedido. */
  @Test
  void organizationKeyWithoutTheTargetAccountDoesNotRepeatTheResourceOfTheTarget() {
    String key = newKey();
    HttpResponse<String> forX1 =
        post(
            WIDGETS + "?account_id=" + db.x1,
            headers(bearer(db.xOrgKey), KEY, key),
            widget("target"));
    HttpResponse<String> withoutTarget =
        post(WIDGETS, headers(bearer(db.xOrgKey), KEY, key), widget("target"));

    assertThat(forX1.statusCode()).isEqualTo(201);
    assertThat(withoutTarget.statusCode()).isEqualTo(422);
    assertThat(code(withoutTarget)).isEqualTo("idempotency_key_reused");
    assertThat(withoutTarget.body()).doesNotContain(id(forX1));
  }

  @Test
  void purgedOrInvisibleResourceAnswersTheSame409WithoutRecreating() {
    String purgedKey = newKey();
    String movedKey = newKey();
    String purged = id(post(WIDGETS, headers(bearer(db.x1Key), KEY, purgedKey), widget("p")));
    String moved = id(post(WIDGETS, headers(bearer(db.x1Key), KEY, movedKey), widget("p")));
    db.update("DELETE FROM idem_test.widget WHERE id = ?::uuid", purged);
    db.update("UPDATE idem_test.widget SET account_id = ? WHERE id = ?::uuid", db.x2, moved);
    int calls = IdempotencyTestController.BUSINESS_CALLS.get();

    HttpResponse<String> afterPurge =
        post(WIDGETS, headers(bearer(db.x1Key), KEY, purgedKey), widget("p"));
    HttpResponse<String> afterMove =
        post(WIDGETS, headers(bearer(db.x1Key), KEY, movedKey), widget("p"));

    for (HttpResponse<String> response : List.of(afterPurge, afterMove)) {
      assertThat(response.statusCode()).isEqualTo(409);
      assertThat(code(response)).isEqualTo("idempotency_resource_unavailable");
      assertThat(response.headers().firstValue("Retry-After")).isEmpty();
      assertThat(response.body()).doesNotContain(purged).doesNotContain(moved);
    }
    assertThat(bodyWithoutRequestId(afterPurge)).isEqualTo(bodyWithoutRequestId(afterMove));
    assertThat(headersWithoutRequestId(afterPurge)).isEqualTo(headersWithoutRequestId(afterMove));
    assertThat(IdempotencyTestController.BUSINESS_CALLS.get()).isEqualTo(calls);
    assertThat(db.widgetIds(db.x1)).isEmpty();
  }

  // Mesma transação

  @Test
  void failureAfterTheRecordIsWrittenLeavesNothingAndTheRepetitionRunsAgain() {
    assertFailureLeavesNothing("before-commit");
  }

  @Test
  void failureAtCommitLeavesNothingAndTheRepetitionRunsAgain() {
    assertFailureLeavesNothing("at-commit");
  }

  private void assertFailureLeavesNothing(String failure) {
    String key = newKey();
    HttpResponse<String> failed =
        post(
            WIDGETS,
            headers(bearer(db.x1Key), KEY, key, IdempotencyTestController.FAIL, failure),
            widget("fail"));

    assertThat(failed.statusCode()).isEqualTo(500);
    assertThat(db.recordCount()).isZero();
    assertThat(db.widgetIds(db.x1)).isEmpty();

    HttpResponse<String> again = post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("fail"));
    assertThat(again.statusCode()).isEqualTo(201);
    assertThat(db.widgetIds(db.x1)).containsExactly(id(again));
    assertThat(db.recordsOf(id(again))).hasSize(1);
    assertThat(db.advisoryLocks()).isEmpty();
  }

  // Validade

  @Test
  void recordIsRepeatedUntilJustBefore24HoursAndReplacedAt24Hours() {
    String key = newKey();
    String first = id(post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("v")));

    clock.advance(Duration.ofHours(23).plusMinutes(59));
    HttpResponse<String> before = post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("v"));
    clock.set(IdempotencyTestDatabase.START.plus(Duration.ofHours(24)));
    HttpResponse<String> at = post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("v"));
    HttpResponse<String> after = post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("v"));

    assertThat(id(before)).isEqualTo(first);
    assertThat(at.statusCode()).isEqualTo(201);
    assertThat(id(at)).isNotEqualTo(first);
    assertThat(id(after)).isEqualTo(id(at));
    assertThat(db.widgetIds(db.x1)).containsExactly(first, id(at));
    assertThat(db.recordCount()).isEqualTo(1);
    assertThat(db.recordsOf(first)).isEmpty();
    assertThat(
            db.strings(
                "SELECT (expires_at - created_at = interval '24 hours')::text || ' '"
                    + " || (created_at = '2026-06-02T09:00:00Z'::timestamptz)::text"
                    + " FROM public.idempotency_record"))
        .containsExactly("true true");
  }

  @Test
  void expiredRecordWithAnotherBodyCreatesInsteadOfRefusing() {
    String key = newKey();
    post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("old"));
    clock.advance(Duration.ofHours(24));

    HttpResponse<String> other = post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("new"));

    assertThat(other.statusCode()).isEqualTo(201);
    assertThat(db.widgetIds(db.x1)).hasSize(2);
  }

  // Cabeçalho

  @Test
  void malformedKeysAreRefusedBeforeTheDatabase() {
    String secretLike = LogTestData.credentialSecret();
    List<List<String>> cases =
        List.of(
            List.of(KEY + ": "),
            List.of(KEY + ": " + "k".repeat(256)),
            List.of(KEY + ": " + secretLike + "k".repeat(300)),
            List.of(KEY + ": cha\tve-" + secretLike),
            List.of(KEY + ": chavé-" + secretLike),
            List.of(KEY + ": " + secretLike, KEY + ": " + secretLike),
            List.of(KEY + ": " + secretLike, KEY + ": outra"));
    int calls = IdempotencyTestController.BUSINESS_CALLS.get();
    for (List<String> headerLines : cases) {
      recording().clear();
      List<String> lines = new ArrayList<>(headerLines);
      lines.add("Authorization: " + bearer(db.x1Key));
      lines.add("Content-Type: application/json");
      String response = raw("POST", WIDGETS, lines, widget("h"));

      assertThat(response).as(headerLines.toString()).startsWith("HTTP/1.1 422");
      assertThat(response).contains("\"validation_failed\"").contains("\"Idempotency-Key\"");
      assertThat(response).doesNotContain(secretLike);
      assertThat(recording().statements())
          .as(headerLines.toString())
          .noneMatch(sql -> sql.contains("idempotency_record"))
          .noneMatch(sql -> sql.contains("advisory"))
          .noneMatch(sql -> sql.contains("open_tenant_context"))
          .noneMatch(sql -> sql.contains("idem_test"));
    }
    // Outro caractere de controle, como o DEL, nem chega à aplicação: o Tomcat recusa a linha.
    String del =
        raw(
            "POST",
            WIDGETS,
            List.of(
                KEY + ": chave\u007f" + secretLike,
                "Authorization: " + bearer(db.x1Key),
                "Content-Type: application/json"),
            widget("h"));
    assertThat(del).startsWith("HTTP/1.1 400").doesNotContain(secretLike);
    assertThat(IdempotencyTestController.BUSINESS_CALLS.get()).isEqualTo(calls);
    assertThat(db.recordCount()).isZero();
  }

  /**
   * Caractere cujo UTF-8 traz byte de 0x80 a 0x9F, como o emoji e o euro: o Tomcat lê o cabeçalho
   * como ISO-8859-1, o byte vira controle C1, e o firewall do Spring Security recusa o valor quando
   * o interceptor o lê. A resposta é 422, sem eco do valor e sem log de erro.
   */
  @Test
  void keyThatTheFirewallRefusesIsA422WithoutErrorLog() {
    String secretLike = LogTestData.credentialSecret();
    int calls = IdempotencyTestController.BUSINESS_CALLS.get();
    List<String> lines;
    List<String> responses = new ArrayList<>();
    try (CapturedLogs captured = CapturedLogs.start()) {
      for (String value :
          List.of("chave\uD83D\uDD11" + secretLike, "pedido-\u20AC-" + secretLike)) {
        recording().clear();
        String response =
            raw(
                "POST",
                WIDGETS,
                List.of(
                    KEY + ": " + value,
                    "Authorization: " + bearer(db.x1Key),
                    "Content-Type: application/json"),
                widget("h"));
        responses.add(response);
        assertThat(recording().statements())
            .noneMatch(sql -> sql.contains("idempotency_record"))
            .noneMatch(sql -> sql.contains("idem_test"));
      }
      lines = captured.lines();
    }
    for (String response : responses) {
      assertThat(response).startsWith("HTTP/1.1 422");
      assertThat(response)
          .contains("\"validation_failed\"")
          .contains("\"Idempotency-Key\"")
          .contains("\"invalid_format\"")
          .doesNotContain(secretLike);
    }
    assertThat(lines).noneMatch(line -> line.contains("\"level\":\"ERROR\""));
    assertThat(lines).noneMatch(line -> line.contains(secretLike));
    assertThat(IdempotencyTestController.BUSINESS_CALLS.get()).isEqualTo(calls);
    assertThat(db.recordCount()).isZero();
  }

  /**
   * Outro cabeçalho que o firewall recusa ao ser lido depois da cadeia de filtros sai como a recusa
   * do firewall na entrada: 400 {@code bad_request} no modelo de erro, sem log de erro.
   */
  @Test
  void otherHeaderThatTheFirewallRefusesLateIsA400WithoutErrorLog() {
    String secretLike = LogTestData.credentialSecret();
    String response;
    List<String> lines;
    try (CapturedLogs captured = CapturedLogs.start()) {
      response =
          raw(
              "POST",
              WIDGETS,
              List.of(
                  TestHolds.HEADER + ": trava-\u20AC-" + secretLike,
                  "Authorization: " + bearer(db.x1Key),
                  "Content-Type: application/json"),
              widget("h"));
      lines = captured.lines();
    }
    assertThat(response).startsWith("HTTP/1.1 400");
    assertThat(response).contains("\"bad_request\"").contains("\"request_id\"");
    assertThat(response).doesNotContain(secretLike);
    assertThat(lines).noneMatch(line -> line.contains("\"level\":\"ERROR\""));
    assertThat(db.widgetIds(db.x1)).isEmpty();
  }

  @Test
  void getPutAndDeleteIgnoreTheHeaderAndTouchNoRecord() {
    String any = WIDGETS + "/any-method";
    for (String method : List.of("GET", "PUT", "DELETE")) {
      recording().clear();
      for (String key : List.of(newKey(), newKey())) {
        HttpResponse<String> response =
            send(method, any, headers(bearer(db.x1Key), KEY, key), null);
        assertThat(response.statusCode()).as(method).isEqualTo(201);
      }
      String malformed =
          raw(method, any, List.of(KEY + ": ", "Authorization: " + bearer(db.x1Key)), "");
      assertThat(malformed).as(method).startsWith("HTTP/1.1 201");
      assertThat(recording().statements())
          .as(method)
          .noneMatch(sql -> sql.contains("idempotency_record"))
          .noneMatch(sql -> sql.contains("advisory"));
    }
    assertThat(db.recordCount()).isZero();
    assertThat(db.widgetIds(db.x1)).hasSize(9);
  }

  // Dono

  @Test
  void ownerComesOnlyFromTheActor() {
    String key = newKey();
    Map<String, String> forged =
        headers(
            bearer(db.x1Key),
            KEY,
            key,
            "X-Owner-Id",
            db.x2.toString(),
            "X-Account-Id",
            db.x2.toString());
    String body = "{\"label\": \"" + db.x2 + "\", \"note\": \"owner_id=" + db.orgY + "\"}";
    HttpResponse<String> created =
        post(WIDGETS + "?owner_id=" + db.x2 + "&owner_type=organization", forged, body);
    HttpResponse<String> byX2 =
        post(
            WIDGETS + "?owner_id=" + db.x2 + "&owner_type=organization",
            headers(bearer(db.x2Key), KEY, key),
            body);

    assertThat(created.statusCode()).isEqualTo(201);
    assertThat(db.recordsOf(id(created)))
        .containsExactly("account " + db.x1 + " " + db.x1 + " production 201");
    assertThat(byX2.statusCode()).isEqualTo(201);
    assertThat(id(byX2)).isNotEqualTo(id(created));
    assertThat(db.recordsOf(id(byX2)))
        .containsExactly("account " + db.x2 + " " + db.x2 + " production 201");
  }

  @Test
  void requestWithoutAnActorFailsClosedWithoutTouchingTheDatabase() {
    MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/test/no-actor");
    request.addHeader(KEY, newKey());
    request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/v1/test/no-actor");
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    SecurityContextHolder.clearContext();
    recording().clear();
    try {
      assertThatThrownBy(() -> noActorProbe.create())
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("actor");
    } finally {
      RequestContextHolder.resetRequestAttributes();
    }
    assertThat(NoActorProbe.CALLS).hasValue(0);
    assertThat(recording().statements())
        .noneMatch(sql -> sql.contains("idempotency_record"))
        .noneMatch(sql -> sql.contains("advisory"))
        .noneMatch(sql -> sql.contains("open_tenant_context"));
    assertThat(db.recordCount()).isZero();
  }

  /** Bean fora do Spring MVC com um método idempotente, chamado sem ator. */
  @org.springframework.boot.test.context.TestComponent
  static class NoActorProbe {

    static final java.util.concurrent.atomic.AtomicInteger CALLS =
        new java.util.concurrent.atomic.AtomicInteger();

    @Idempotent(resource = IdempotencyTestController.RESOURCE)
    public ResponseEntity<?> create() {
      CALLS.incrementAndGet();
      return ResponseEntity.status(201).body(new Created(UUID.randomUUID()));
    }

    record Created(UUID id) implements IdempotentResource {}
  }

  @Test
  void writeScopeIsCheckedBeforeTheRepetition() {
    String key = newKey();
    post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("scope"));
    recording().clear();

    HttpResponse<String> readOnly =
        post(WIDGETS, headers(bearer(db.x1ReadOnly), KEY, key), widget("scope"));

    assertThat(readOnly.statusCode()).isEqualTo(403);
    assertThat(recording().statements()).noneMatch(sql -> sql.contains("idempotency_record"));
  }

  // Sem chave

  @Test
  void postWithoutTheKeyRunsWithoutRecordAndWithoutLock() throws Exception {
    HttpResponse<String> first = post(WIDGETS, headers(bearer(db.x1Key)), widget("nokey"));
    HttpResponse<String> second = post(WIDGETS, headers(bearer(db.x1Key)), widget("nokey"));
    assertThat(first.statusCode()).isEqualTo(201);
    assertThat(second.statusCode()).isEqualTo(201);
    assertThat(id(second)).isNotEqualTo(id(first));
    assertThat(db.recordCount()).isZero();

    TestHolds.Hold hold = holds.arm("nokey-held");
    CompletableFuture<HttpResponse<String>> held =
        sendAsync(
            "POST",
            WIDGETS,
            headers(bearer(db.x1Key), TestHolds.HEADER, "nokey-held"),
            widget("x"));
    hold.awaitEntered();
    List<String> locksWithoutKey = db.advisoryLocks();
    hold.release();
    assertThat(held.get(20, TimeUnit.SECONDS).statusCode()).isEqualTo(201);
    assertThat(locksWithoutKey).isEmpty();

    // Controle: com a chave, a requisição retida segura a trava.
    TestHolds.Hold keyed = holds.arm("keyed-held");
    CompletableFuture<HttpResponse<String>> keyedRequest =
        sendAsync(
            "POST",
            WIDGETS,
            headers(bearer(db.x1Key), KEY, newKey(), TestHolds.HEADER, "keyed-held"),
            widget("x"));
    keyed.awaitEntered();
    List<String> locksWithKey = db.advisoryLocks();
    keyed.release();
    assertThat(keyedRequest.get(20, TimeUnit.SECONDS).statusCode()).isEqualTo(201);
    assertThat(locksWithKey).hasSize(1);
  }

  @Test
  void postWithoutKeyThenWithKeyCreatesTwoAndTheKeyedOneRepeats() {
    String key = newKey();
    HttpResponse<String> withoutKey = post(WIDGETS, headers(bearer(db.x1Key)), widget("mix"));
    HttpResponse<String> withKey =
        post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("mix"));
    HttpResponse<String> again = post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("mix"));

    assertThat(withoutKey.statusCode()).isEqualTo(201);
    assertThat(withKey.statusCode()).isEqualTo(201);
    assertThat(id(withKey)).isNotEqualTo(id(withoutKey));
    assertThat(id(again)).isEqualTo(id(withKey));
    assertThat(db.widgetIds(db.x1)).hasSize(2);
  }

  // Travas

  @Test
  void noAdvisoryLockStaysOnThePooledConnection() {
    String key = newKey();
    post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("l"));
    assertThat(db.advisoryLocks()).as("commit").isEmpty();
    post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("l"));
    assertThat(db.advisoryLocks()).as("repetição").isEmpty();
    post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("other"));
    assertThat(db.advisoryLocks()).as("422").isEmpty();
    post(
        WIDGETS,
        headers(bearer(db.x1Key), KEY, newKey(), IdempotencyTestController.FAIL, "before-commit"),
        widget("l"));
    assertThat(db.advisoryLocks()).as("rollback").isEmpty();
    // A mesma conexão do pool de uma conexão atende a chave de novo.
    assertThat(post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget("l")).statusCode())
        .isEqualTo(201);
  }

  // Log

  @Test
  void keyAndBodySecretNeverReachTheLog() {
    String key = "segredo-" + LogTestData.credentialSecret();
    String bodySecret = LogTestData.linkToken();
    String body = widget("log-" + bodySecret);
    Map<String, Integer> statuses = new LinkedHashMap<>();
    List<String> lines;
    try (CapturedLogs captured = CapturedLogs.start()) {
      statuses.put("201", post(WIDGETS, headers(bearer(db.x1Key), KEY, key), body).statusCode());
      statuses.put(
          "422 reused",
          post(WIDGETS, headers(bearer(db.x1Key), KEY, key), widget(bodySecret)).statusCode());
      statuses.put(
          "422 header",
          Integer.parseInt(
              raw(
                      "POST",
                      WIDGETS,
                      List.of(
                          KEY + ": " + key,
                          KEY + ": " + key,
                          "Authorization: " + bearer(db.x1Key),
                          "Content-Type: application/json"),
                      body)
                  .substring(9, 12)));
      String purgeKey = key + "-p";
      String purged = id(post(WIDGETS, headers(bearer(db.x1Key), KEY, purgeKey), body));
      db.update("DELETE FROM idem_test.widget WHERE id = ?::uuid", purged);
      statuses.put(
          "409", post(WIDGETS, headers(bearer(db.x1Key), KEY, purgeKey), body).statusCode());
      statuses.put(
          "500",
          post(
                  WIDGETS,
                  headers(
                      bearer(db.x1Key),
                      KEY,
                      key + "-f",
                      IdempotencyTestController.FAIL,
                      "at-commit"),
                  body)
              .statusCode());
      lines = captured.lines();
    }
    assertThat(statuses)
        .containsExactly(
            Map.entry("201", 201),
            Map.entry("422 reused", 422),
            Map.entry("422 header", 422),
            Map.entry("409", 409),
            Map.entry("500", 500));
    assertThat(lines).isNotEmpty();
    for (String value : List.of(key, bodySecret)) {
      for (String form : forms(value)) {
        assertThat(lines).noneMatch(line -> line.contains(form));
      }
    }
  }

  // Isolamento por SQL direto

  @Test
  void accountScopeSeesOnlyRowsOfItsAccount() throws SQLException {
    Rows rows = insertRowsOfEveryOwner();
    try (Connection api = db.connectAs("app_api")) {
      api.setAutoCommit(false);
      open(api, "account", PRODUCTION, db.orgX, db.x1);
      assertThat(ids(api, "SELECT id::text FROM public.idempotency_record ORDER BY id"))
          .containsExactlyInAnyOrder(rows.x1, rows.orgOnBehalfOfX1);
      assertThat(ids(api, "SELECT count(*)::text FROM public.idempotency_record"))
          .containsExactly("2");
      assertThat(
              ids(
                  api,
                  "SELECT r.id::text FROM public.idempotency_record r"
                      + " LEFT JOIN public.account a ON a.id = r.account_id"))
          .containsExactlyInAnyOrder(rows.x1, rows.orgOnBehalfOfX1);
      api.rollback();
    }
  }

  @Test
  void orgScopeSeesTheOrganizationAndItsAccountsAndNothingElse() throws SQLException {
    Rows rows = insertRowsOfEveryOwner();
    try (Connection api = db.connectAs("app_api")) {
      api.setAutoCommit(false);
      open(api, "org", PRODUCTION, db.orgX, null);
      assertThat(ids(api, "SELECT id::text FROM public.idempotency_record"))
          .containsExactlyInAnyOrder(rows.x1, rows.x2, rows.orgX, rows.orgOnBehalfOfX1);
      api.rollback();
      open(api, "org", SANDBOX, db.orgX, null);
      assertThat(ids(api, "SELECT id::text FROM public.idempotency_record"))
          .containsExactlyInAnyOrder(rows.orgXSandbox, rows.x3Sandbox);
      api.rollback();
    }
  }

  @Test
  void insertsWithAnotherOwnerOrTenantAreRefused() throws SQLException {
    byte[] hash = randomHash();
    // owner_type, owner_id, organization_id, account_id, environment
    Object[][] attempts = {
      {"account", db.x2, db.orgX, db.x2, PRODUCTION},
      {"account", db.x2, db.orgX, db.x1, PRODUCTION},
      {"account", db.y1, db.orgY, db.y1, PRODUCTION},
      {"account", db.y1, db.orgX, db.y1, PRODUCTION},
      {"organization", db.orgY, db.orgY, null, PRODUCTION},
      {"organization", db.orgY, db.orgX, db.x1, PRODUCTION},
      {"organization", db.orgX, db.orgX, null, PRODUCTION},
      {"account", db.x1, db.orgX, db.x1, SANDBOX},
      {"account", db.x3Sandbox, db.orgX, db.x3Sandbox, SANDBOX},
    };
    for (Object[] attempt : attempts) {
      try (Connection api = db.connectAs("app_api")) {
        api.setAutoCommit(false);
        open(api, "account", PRODUCTION, db.orgX, db.x1);
        assertThatThrownBy(() ->
                insert(
                    api,
                    (String) attempt[0],
                    (UUID) attempt[1],
                    (UUID) attempt[2],
                    (UUID) attempt[3],
                    (String) attempt[4],
                    hash))
            .as(java.util.Arrays.toString(attempt))
            .isInstanceOf(SQLException.class)
            .satisfies(error ->
                assertThat(((SQLException) error).getSQLState()).isIn("42501", "23514", "23503"));
        api.rollback();
      }
    }
    // Controle: a linha da própria conta passa. A da organização agindo na própria conta também
    // passa, porque leva as colunas de tenant do escopo da requisição.
    try (Connection api = db.connectAs("app_api")) {
      api.setAutoCommit(false);
      open(api, "account", PRODUCTION, db.orgX, db.x1);
      insert(api, "account", db.x1, db.orgX, db.x1, PRODUCTION, hash);
      insert(api, "organization", db.orgX, db.orgX, db.x1, PRODUCTION, hash);
      api.rollback();
    }
  }

  @Test
  void updateIsRefusedAndDeleteOfAnotherTenantAffectsNothing() throws SQLException {
    Rows rows = insertRowsOfEveryOwner();
    try (Connection api = db.connectAs("app_api")) {
      api.setAutoCommit(false);
      open(api, "account", PRODUCTION, db.orgX, db.x1);
      for (String column :
          List.of(
              "resource_id = gen_random_uuid()",
              "request_sha256 = request_sha256",
              "owner_id = owner_id",
              "status_http = 200",
              "expires_at = expires_at")) {
        assertThatThrownBy(
                () -> ids(api, "UPDATE public.idempotency_record SET " + column + " RETURNING 1"))
            .as(column)
            .isInstanceOfSatisfying(
                SQLException.class, error -> assertThat(error.getSQLState()).isEqualTo("42501"));
        api.rollback();
        open(api, "account", PRODUCTION, db.orgX, db.x1);
      }
      for (String other : List.of(rows.x2, rows.orgX, rows.y1, rows.orgXSandbox)) {
        try (PreparedStatement delete =
            api.prepareStatement("DELETE FROM public.idempotency_record WHERE id = ?::uuid")) {
          delete.setString(1, other);
          assertThat(delete.executeUpdate()).isZero();
        }
      }
      api.rollback();
    }
    assertThat(db.recordCount()).isEqualTo(7);
  }

  @Test
  void uniquenessDoesNotCrossTenants() throws SQLException {
    byte[] keyHash = randomHash();
    insertAsAdmin("account", db.x1, db.orgX, db.x1, PRODUCTION, keyHash);
    try (Connection api = db.connectAs("app_api")) {
      api.setAutoCommit(false);
      open(api, "account", PRODUCTION, db.orgY, db.y1);
      insert(api, "account", db.y1, db.orgY, db.y1, PRODUCTION, keyHash);
      api.rollback();
      open(api, "account", PRODUCTION, db.orgX, db.x2);
      insert(api, "account", db.x2, db.orgX, db.x2, PRODUCTION, keyHash);
      api.rollback();
    }
  }

  /** A consulta do repositório filtra o ambiente por conta própria, sem depender da RLS. */
  @Test
  void repositoryQueryFiltersTheEnvironmentEvenWithoutRowLevelSecurity() throws SQLException {
    String route = "/v1/test/idempotency/widgets";
    IdempotencyKey key = IdempotencyKey.parse(List.of("env-" + newKey()));
    byte[] keyHash = sha256(key.value());
    String production =
        insertAsAdmin("organization", db.orgX, db.orgX, null, PRODUCTION, keyHash, route);
    String sandbox = insertAsAdmin("organization", db.orgX, db.orgX, null, SANDBOX, keyHash, route);
    try (Connection admin = db.admin()) {
      IdempotencyRecordRepository repository =
          new IdempotencyRecordRepository(new SingleConnectionDataSource(admin, true));
      RecordKey.Owner owner = new RecordKey.Owner("organization", db.orgX);
      assertThat(
              repository.find(new RecordKey(SANDBOX, owner, "POST", route, key)).orElseThrow().id())
          .hasToString(sandbox);
      assertThat(
              repository
                  .find(new RecordKey(PRODUCTION, owner, "POST", route, key))
                  .orElseThrow()
                  .id())
          .hasToString(production);
    }
  }

  // Apoio

  private int callsBefore;

  @org.junit.jupiter.api.BeforeEach
  void rememberCalls() {
    callsBefore = IdempotencyTestController.BUSINESS_CALLS.get();
  }

  private record Rows(
      String x1,
      String x2,
      String orgX,
      String orgOnBehalfOfX1,
      String orgXSandbox,
      String x3Sandbox,
      String y1) {}

  private Rows insertRowsOfEveryOwner() throws SQLException {
    byte[] hash = randomHash();
    String x1 = insertAsAdmin("account", db.x1, db.orgX, db.x1, PRODUCTION, hash);
    String x2 = insertAsAdmin("account", db.x2, db.orgX, db.x2, PRODUCTION, hash);
    String orgX = insertAsAdmin("organization", db.orgX, db.orgX, null, PRODUCTION, hash);
    String onBehalf =
        insertAsAdmin("organization", db.orgX, db.orgX, db.x1, PRODUCTION, randomHash());
    String orgXSandbox = insertAsAdmin("organization", db.orgX, db.orgX, null, SANDBOX, hash);
    String y1 = insertAsAdmin("account", db.y1, db.orgY, db.y1, PRODUCTION, hash);
    String x3 = insertAsAdmin("account", db.x3Sandbox, db.orgX, db.x3Sandbox, SANDBOX, hash);
    return new Rows(x1, x2, orgX, onBehalf, orgXSandbox, x3, y1);
  }

  private String insertAsAdmin(
      String ownerType,
      UUID owner,
      UUID organization,
      @Nullable UUID account,
      String environment,
      byte[] keyHash)
      throws SQLException {
    return insertAsAdmin(
        ownerType, owner, organization, account, environment, keyHash, "/v1/test/route");
  }

  private String insertAsAdmin(
      String ownerType,
      UUID owner,
      UUID organization,
      @Nullable UUID account,
      String environment,
      byte[] keyHash,
      String route)
      throws SQLException {
    try (Connection admin = db.admin()) {
      return insert(admin, ownerType, owner, organization, account, environment, keyHash, route);
    }
  }

  private static String insert(
      Connection connection,
      String ownerType,
      UUID owner,
      UUID organization,
      @Nullable UUID account,
      String environment,
      byte[] keyHash)
      throws SQLException {
    return insert(
        connection,
        ownerType,
        owner,
        organization,
        account,
        environment,
        keyHash,
        "/v1/test/route");
  }

  private static String insert(
      Connection connection,
      String ownerType,
      UUID owner,
      UUID organization,
      @Nullable UUID account,
      String environment,
      byte[] keyHash,
      String route)
      throws SQLException {
    UUID id = UUID.randomUUID();
    OffsetDateTime created =
        OffsetDateTime.ofInstant(Instant.parse("2026-06-01T09:00:00Z"), ZoneOffset.UTC);
    try (PreparedStatement statement =
        connection.prepareStatement(
            "INSERT INTO public.idempotency_record (id, organization_id, account_id, environment,"
                + " owner_type, owner_id, method, route, idempotency_key_sha256, request_sha256,"
                + " resource_type, resource_id, status_http, created_at, expires_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, 'POST', ?, ?, ?, 'test_widget', ?, 201, ?, ?)")) {
      statement.setObject(1, id);
      statement.setObject(2, organization);
      statement.setObject(3, account, Types.OTHER);
      statement.setString(4, environment);
      statement.setString(5, ownerType);
      statement.setObject(6, owner);
      statement.setString(7, route);
      statement.setBytes(8, keyHash);
      statement.setBytes(9, randomHash());
      statement.setObject(10, UUID.randomUUID());
      statement.setObject(11, created);
      statement.setObject(12, created.plusHours(24));
      statement.executeUpdate();
    }
    return id.toString();
  }

  private static void open(
      Connection connection,
      String scope,
      String environment,
      UUID organization,
      @Nullable UUID account)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement("SELECT open_tenant_context(?, ?, ?, ?)")) {
      statement.setString(1, scope);
      statement.setString(2, environment);
      statement.setObject(3, organization, Types.OTHER);
      statement.setObject(4, account, Types.OTHER);
      statement.execute();
    }
  }

  private static List<String> ids(Connection connection, String sql) throws SQLException {
    List<String> values = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(sql);
        var result = statement.executeQuery()) {
      while (result.next()) {
        values.add(result.getString(1));
      }
    }
    return values;
  }

  /** Tabelas da aplicação e do teste com alguma linha que contém o texto. */
  private List<String> tablesContaining(String text) {
    List<String> found = new ArrayList<>();
    for (String table :
        db.strings(
            "SELECT quote_ident(table_schema) || '.' || quote_ident(table_name)"
                + " FROM information_schema.tables WHERE table_type = 'BASE TABLE'"
                + " AND table_schema IN ('public', 'idem_test')")) {
      if (!db.strings(
              "SELECT 1 FROM " + table + " t WHERE position(? in t::text) > 0 LIMIT 1", text)
          .isEmpty()) {
        found.add(table);
      }
    }
    return found;
  }

  private static List<String> forms(String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    return List.of(
        value,
        URLEncoder.encode(value, StandardCharsets.UTF_8),
        Base64.getEncoder().encodeToString(bytes),
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes),
        HexFormat.of().formatHex(bytes));
  }

  static String newKey() {
    return "k-" + UUID.randomUUID();
  }

  private static byte[] randomHash() {
    return sha256(UUID.randomUUID().toString());
  }

  private static byte[] sha256(String text) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.US_ASCII));
    } catch (java.security.NoSuchAlgorithmException error) {
      throw new IllegalStateException(error);
    }
  }

  /** Requisição escrita direto no socket, para cabeçalho repetido, vazio ou com controle. */
  private String raw(String method, String target, List<String> headerLines, String body) {
    byte[] content = body.getBytes(StandardCharsets.UTF_8);
    StringBuilder request =
        new StringBuilder(method)
            .append(' ')
            .append(target)
            .append(" HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n");
    for (String line : headerLines) {
      request.append(line).append("\r\n");
    }
    request.append("Content-Length: ").append(content.length).append("\r\n\r\n");
    try (Socket socket = new Socket("localhost", port)) {
      socket.setSoTimeout(20_000);
      OutputStream out = socket.getOutputStream();
      out.write(request.toString().getBytes(StandardCharsets.UTF_8));
      out.write(content);
      out.flush();
      return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException error) {
      throw new IllegalStateException("Raw HTTP call failed", error);
    }
  }
}
