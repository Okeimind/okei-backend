package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.TestRoutesSecurity;
import io.github.okeimind.api.ratelimit.PublicRouteTestController;
import io.github.okeimind.api.security.RateLimitIT.RemoteAddressFromTheTest;
import io.github.okeimind.db.CredentialFixtures.Credential;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.ops.logging.LogTestData;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

/**
 * Varredura do log JSON com o limite ligado: a chave da credencial vai no {@code Authorization} de
 * requisições que terminam em 200, 404, 422, 429 e 500 e de requisições durante a falha do
 * armazenamento dos baldes, e o {@code key_id} dela com um segredo de canário, num 401. Nenhuma
 * linha traz o identificador da credencial, o {@code key_id}, o segredo, o canário nem a chave do
 * balde gravada na tabela; nenhuma resposta de erro traz esses valores; as métricas do limitador só
 * têm os rótulos da classe do balde e do resultado, e a contagem de redes por bloco troca o
 * resultado pelo nível; os três têm valores de listas fechadas.
 *
 * <p>As requisições chegam por um proxy confiável, com o endereço do cliente no {@code
 * X-Forwarded-For}, e há também falhas de autenticação até o 429 e uma rota pública até o 429, com
 * endereço IPv4 e IPv6. Os endereços e o {@code key_id} que nunca existiu seguem a mesma regra.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import({RemoteAddressFromTheTest.class, TestRoutesSecurity.class, PublicRouteTestController.class})
@TestPropertySource(properties = "okei.ratelimit.trusted-proxies=192.0.2.128/25")
class RateLimitLogScanIT extends ApiTestBase {

  private static final String PROXY = "192.0.2.200";
  private static final String CLIENT = "203.0.113.77";
  private static final String CLIENT_V6 = "2001:db8:77:1::5";
  private static final int FAILURES_PER_MINUTE = 30;

  // Escritos aqui, e não lidos do código: um valor novo na métrica tem de passar por este teste.
  private static final Set<String> BUCKETS =
      Set.of(
          "credential",
          "public_token_otp",
          "public_sign",
          "public_validator_code",
          "public_validator_file",
          "auth_failure_ip",
          "auth_failure_key_id");
  private static final Set<String> RESULTS =
      Set.of(
          "contended",
          "unavailable",
          "saturated",
          "queue_full",
          "table_full",
          "local_full",
          "prefix_bucket",
          "prefix_refused",
          "prefix_full");
  private static final Set<String> NETWORK_LEVELS =
      Set.of("1", "4", "16", "64", "256", "1024", "2048");

  @Autowired MeterRegistry meters;

  private final Map<String, HttpResponse<String>> responses = new LinkedHashMap<>();
  private final String canary = "canario" + LogTestData.letters(16);
  private List<String> lines = List.of();
  private final List<byte[]> bucketKeys = new ArrayList<>();
  private Credential credential;
  private final String inventedKeyId = LogTestData.hexKeptByTheMask(16);

  @BeforeAll
  void sendRequestsCarryingTheCredential() throws Exception {
    setUpApiTest();
    credential = f.x1Key;
    String key = bearer(credential);
    String canaryKey = "Bearer ak_live_" + credential.keyId() + "." + canary;
    String invented = AuthFailureThrottleIT.wrongSecret(inventedKeyId);
    try (CapturedLogs captured = CapturedLogs.start()) {
      responses.put("200", get("/v1/test/baits", key));
      responses.put("401", get("/v1/test/baits", canaryKey));
      responses.put("401 invented", get("/v1/test/baits", invented));
      responses.put("404", get("/v1/test/missing", key));
      responses.put("422", get("/v1/test/number?value=x", key));
      responses.put("500", get("/v1/test/boom", key));
      for (int i = 4; i < 100; i++) {
        get("/v1/test/baits", key);
      }
      responses.put("429", get("/v1/test/baits", key));
      for (int i = 2; i < FAILURES_PER_MINUTE; i++) {
        get("/v1/test/baits", invented);
      }
      responses.put("429 failure", get("/v1/test/baits", invented));
      responses.put("429 failure with the canary", get("/v1/test/baits", canaryKey));
      for (String client : List.of(CLIENT, CLIENT_V6)) {
        responses.put("200 public " + client, sign(client));
        for (int i = 1; i < 30; i++) {
          sign(client);
        }
        responses.put("429 public " + client, sign(client));
      }
      bucketKeys.addAll(db.rateLimitBucketKeys());
      // O balde local nasce do último saldo visto (zero); 10 s depois, o da credencial está cheio e
      // os de 30 por minuto têm 5 fichas.
      clock.advance(Duration.ofSeconds(10));
      try (Connection admin = db.admin();
          Statement statement = admin.createStatement()) {
        statement.execute("REVOKE ALL ON public.rate_limit_bucket FROM app_api");
        try {
          responses.put("200 store down", get("/v1/test/baits", key));
          responses.put("500 store down", get("/v1/test/boom", key));
          responses.put("401 store down", get("/v1/test/baits", invented));
          for (int i = 1; i < 5; i++) {
            get("/v1/test/baits", invented);
          }
          responses.put("429 store down", get("/v1/test/baits", invented));
          responses.put("200 public store down", sign(CLIENT_V6));
        } finally {
          statement.execute(
              "GRANT SELECT, INSERT, UPDATE, DELETE ON public.rate_limit_bucket TO app_api");
        }
      }
      lines = captured.lines();
    }
  }

  private HttpResponse<String> get(String path, String authorization) {
    Map<String, String> headers = through(CLIENT);
    headers.put("Authorization", authorization);
    return http.send("GET", path, headers, null);
  }

  private HttpResponse<String> sign(String client) {
    return http.send("POST", PublicRouteTestController.SIGN, through(client), null);
  }

  /** Cabeçalhos da requisição que chega pelo proxy confiável. */
  private static Map<String, String> through(String client) {
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put(RemoteAddressFromTheTest.HEADER, PROXY);
    headers.put("X-Forwarded-For", client);
    return headers;
  }

  @Test
  void everyRequestEndedWithTheExpectedStatus() {
    responses.forEach((name, response) ->
        assertThat(String.valueOf(response.statusCode())).as(name).isEqualTo(name.substring(0, 3)));
  }

  @Test
  void captureSawTheStoreFailureSignal() {
    assertThat(lines).anyMatch(line -> line.contains("ratelimit_store_unavailable"));
  }

  @Test
  void noLogLineCarriesTheCredentialTheSecretOrTheBucketKey() {
    List<String> leaks = new ArrayList<>();
    for (String line : lines) {
      for (String sensitive : sensitiveValues()) {
        if (line.contains(sensitive)) {
          leaks.add(line);
        }
      }
    }
    assertThat(leaks).isEmpty();
  }

  @Test
  void noErrorResponseCarriesThem() {
    assertThat(bucketKeys).isNotEmpty();
    responses.forEach((name, response) -> {
      if (response.statusCode() >= 400) {
        for (String sensitive : sensitiveValues()) {
          assertThat(response.body()).as(name).doesNotContain(sensitive);
          assertThat(response.headers().map().toString()).as(name).doesNotContain(sensitive);
        }
      }
    });
  }

  @Test
  void limiterMetricsOnlyCarryTheBucketClassAndTheResult() {
    List<Meter> limiter =
        meters.getMeters().stream()
            .filter(meter -> meter.getId().getName().startsWith("okei.ratelimit"))
            .toList();

    assertThat(limiter)
        .extracting(meter -> meter.getId().getName())
        .contains("okei.ratelimit.store_failure", "okei.ratelimit.prefix_networks");
    for (Meter meter : limiter) {
      Map<String, Set<String>> allowed =
          meter.getId().getName().equals("okei.ratelimit.prefix_networks")
              ? Map.of("bucket", BUCKETS, "at_least", NETWORK_LEVELS)
              : Map.of("bucket", BUCKETS, "result", RESULTS);
      assertThat(meter.getId().getTags())
          .as(meter.getId().getName())
          .allSatisfy(tag -> {
            assertThat(tag.getKey()).isIn(allowed.keySet());
            assertThat(tag.getValue()).isIn(allowed.get(tag.getKey()));
          });
      for (String sensitive : sensitiveValues()) {
        assertThat(meter.getId().toString()).doesNotContain(sensitive);
      }
    }
  }

  /**
   * Identificador, {@code key_id}, segredo, canário e chave do balde, em texto e codificados, crus
   * e como a máscara do log os deixaria.
   */
  private Set<String> sensitiveValues() {
    Set<String> raw = new LinkedHashSet<>();
    String id = credential.id().toString();
    raw.add(id);
    raw.add(id.replace("-", ""));
    raw.add(credential.keyId());
    raw.add(credential.secret());
    raw.add(canary);
    raw.add(inventedKeyId);
    raw.addAll(List.of(PROXY, CLIENT, CLIENT_V6, "2001:db8:77:1:0:0:0:5", "2001:db8:77:1:"));
    // Os bits que entram no resumo do balde, em hexadecimal.
    raw.addAll(List.of("cb00714d", "c00002c8", "20010db800770001"));
    Set<String> prefixed = new LinkedHashSet<>(List.of(credential.secret()));
    for (byte[] key : bucketKeys) {
      prefixed.add(HexFormat.of().formatHex(key));
      prefixed.add(HexFormat.of().withUpperCase().formatHex(key));
      prefixed.add(Base64.getEncoder().encodeToString(key));
      prefixed.add(Base64.getUrlEncoder().withoutPadding().encodeToString(key));
    }
    Set<String> values = new LinkedHashSet<>();
    raw.forEach(value -> values.addAll(LogTestData.loggedForms(value)));
    // Máscara antes do corte: ela conta os dígitos do valor inteiro.
    prefixed.forEach(
        value -> LogTestData.loggedForms(value).forEach(form -> values.add(form.substring(0, 16))));
    return values;
  }
}
