package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.db.CredentialFixtures.Credential;
import io.github.okeimind.ops.CapturedLogs;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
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

/**
 * Varredura do log JSON com o limite ligado: a chave da credencial vai no {@code Authorization} de
 * requisições que terminam em 200, 404, 422, 429 e 500 e de requisições durante a falha do
 * armazenamento dos baldes, e o {@code key_id} dela com um segredo de canário, num 401. Nenhuma
 * linha traz o identificador da credencial, o {@code key_id}, o segredo, o canário nem a chave do
 * balde gravada na tabela; nenhuma resposta de erro traz esses valores; as métricas do limitador só
 * têm os rótulos da classe do balde e do resultado.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RateLimitLogScanIT extends ApiTestBase {

  @Autowired MeterRegistry meters;

  private final Map<String, HttpResponse<String>> responses = new LinkedHashMap<>();
  private final String canary = "canario" + HexFormat.of().formatHex(random(16));
  private List<String> lines = List.of();
  private final List<byte[]> bucketKeys = new ArrayList<>();
  private Credential credential;

  @BeforeAll
  void sendRequestsCarryingTheCredential() throws Exception {
    setUpApiTest();
    credential = f.x1Key;
    String key = bearer(credential);
    String canaryKey = "Bearer ak_live_" + credential.keyId() + "." + canary;
    try (CapturedLogs captured = CapturedLogs.start()) {
      responses.put("200", http.get("/v1/test/baits", key));
      responses.put("401", http.get("/v1/test/baits", canaryKey));
      responses.put("404", http.get("/v1/test/missing", key));
      responses.put("422", http.get("/v1/test/number?value=x", key));
      responses.put("500", http.get("/v1/test/boom", key));
      for (int i = responses.size() - 1; i < 100; i++) {
        http.get("/v1/test/baits", key);
      }
      responses.put("429", http.get("/v1/test/baits", key));
      readBucketKeys();
      // O balde local nasce do último saldo visto (zero); 10 s depois, ele está cheio.
      clock.advance(java.time.Duration.ofSeconds(10));
      try (Connection admin = db.admin();
          Statement statement = admin.createStatement()) {
        statement.execute("REVOKE ALL ON public.rate_limit_bucket FROM app_api");
        try {
          responses.put("200 store down", http.get("/v1/test/baits", key));
          responses.put("500 store down", http.get("/v1/test/boom", key));
        } finally {
          statement.execute(
              "GRANT SELECT, INSERT, UPDATE, DELETE ON public.rate_limit_bucket TO app_api");
        }
      }
      lines = captured.lines();
    }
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

    assertThat(limiter).isNotEmpty();
    for (Meter meter : limiter) {
      assertThat(meter.getId().getTags())
          .allSatisfy(tag -> assertThat(tag.getKey()).isIn("bucket", "result"));
      assertThat(meter.getId().toString()).doesNotContain(credential.id().toString());
    }
  }

  private void readBucketKeys() throws Exception {
    try (Connection admin = db.admin();
        Statement statement = admin.createStatement();
        ResultSet rows = statement.executeQuery("SELECT key_hmac FROM public.rate_limit_bucket")) {
      while (rows.next()) {
        bucketKeys.add(rows.getBytes(1));
      }
    }
    assertThat(bucketKeys).isNotEmpty();
  }

  /** Identificador, {@code key_id}, segredo, canário e chave do balde, em texto e codificados. */
  private Set<String> sensitiveValues() {
    Set<String> values = new LinkedHashSet<>();
    String id = credential.id().toString();
    values.add(id);
    values.add(id.replace("-", ""));
    values.add(credential.keyId());
    values.add(credential.secret());
    values.add(credential.secret().substring(0, 16));
    values.add(canary);
    for (byte[] key : bucketKeys) {
      values.add(HexFormat.of().formatHex(key).substring(0, 16));
      values.add(HexFormat.of().withUpperCase().formatHex(key).substring(0, 16));
      values.add(Base64.getEncoder().encodeToString(key).substring(0, 16));
      values.add(Base64.getUrlEncoder().withoutPadding().encodeToString(key).substring(0, 16));
    }
    return values;
  }

  private static byte[] random(int size) {
    byte[] bytes = new byte[size];
    new SecureRandom().nextBytes(bytes);
    return bytes;
  }
}
