package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.SecurityLoggerLevels;
import io.github.okeimind.db.CredentialFixtures.Credential;
import io.github.okeimind.ops.CapturedLogs;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * Varredura do log JSON da aplicação com a chave de API em todo lugar por onde ela pode chegar:
 * cabeçalho, query string, caminho, corpo e {@code X-Request-Id}, em requisições que terminam em
 * 200, 400, 401, 403, 404, 413, 422 e 500 e em exceção lançada dentro do filtro de chave. Nenhuma
 * linha traz a chave, o segredo, o {@code key_id}, o hash (hexadecimal, base64 ou base64url) nem o
 * cabeçalho {@code Authorization}; nenhuma resposta de erro ecoa a chave.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApiKeyLogScanIT extends ApiTestBase {

  private final Map<String, HttpResponse<String>> responses = new LinkedHashMap<>();
  private List<String> lines = List.of();
  private Credential valid;
  private Credential revoked;

  @BeforeAll
  void sendRequestsCarryingTheKey() {
    setUpApiTest();
    valid = f.x1Key;
    revoked = f.x1Revoked;
    String key = valid.key();
    String secret = valid.secret();
    String encodedKey = URLEncoder.encode(key, StandardCharsets.UTF_8);
    String body = "{\"label\": \"x1-" + secret + "\", \"key\": \"" + key + "\"}";
    Map<String, String> everywhere = new LinkedHashMap<>();
    everywhere.put("Authorization", bearer(valid));
    everywhere.put("X-Request-Id", key);
    everywhere.put("X-Api-Key", key);
    everywhere.put("Content-Type", "application/json");
    Map<String, String> revokedEverywhere = new LinkedHashMap<>(everywhere);
    revokedEverywhere.put("Authorization", bearer(revoked));
    String query = "?api_key=" + encodedKey + "&secret=" + secret + "&key_id=" + valid.keyId();

    try (CapturedLogs captured = CapturedLogs.start()) {
      call("200", "GET", "/v1/test/baits" + query, everywhere, null);
      call("201", "POST", "/v1/test/baits" + query, everywhere, body);
      call(
          "400 malformed body",
          "POST",
          "/v1/test/echo" + query,
          everywhere,
          "{\"key\": \"" + key + "\",");
      call("400 firewall", "GET", "/v1/test/baits;" + secret + query, everywhere, null);
      call(
          "401 no header",
          "GET",
          "/v1/test/" + encodedKey + query,
          Map.of("X-Request-Id", key),
          null);
      call("401 revoked", "GET", "/v1/test/baits/" + secret + query, revokedEverywhere, null);
      call("401 secret in the path", "GET", "/v1/" + secret, revokedEverywhere, null);
      call("403 scope", "GET", "/v1/test/webhooks" + query, everywhere, null);
      call(
          "403 account",
          "GET",
          "/v1/test/baits" + query,
          withAuthorization(everywhere, f.xOffKey),
          null);
      call("404 route", "GET", "/v1/test/missing/" + encodedKey + query, everywhere, null);
      call("404 resource", "GET", "/v1/test/baits/" + secret + query, everywhere, null);
      call(
          "404 target",
          "GET",
          "/v1/test/baits" + query + "&account_id=" + UUID.randomUUID(),
          withAuthorization(everywhere, f.xOrgKey),
          null);
      call(
          "422 target",
          "GET",
          "/v1/test/baits" + query + "&account_id=" + secret,
          withAuthorization(everywhere, f.xOrgKey),
          null);
      call(
          "413 body",
          "POST",
          "/v1/test/echo" + query,
          everywhere,
          "{\"key\": \"" + (key + " ").repeat(262_144 / key.length() + 1) + "\"}");
      call("404 outside the api", "GET", "/" + encodedKey + query, everywhere, null);
      call("422", "GET", "/v1/test/number?value=" + secret, everywhere, null);
      call("500", "GET", "/v1/test/boom?detail=" + encodedKey, everywhere, null);
      call(
          "500 inside the filter",
          "GET",
          "/v1/test/baits" + query + "&account_id=" + ApiTestConfiguration.EXPLODE,
          everywhere,
          null);
      lines = captured.lines();
    }
  }

  @Test
  void everyRequestEndedWithTheExpectedStatus() {
    Map<String, Integer> statuses = new LinkedHashMap<>();
    responses.forEach((name, response) -> statuses.put(name, response.statusCode()));
    statuses.forEach((name, status) ->
        assertThat(String.valueOf(status)).as(name).isEqualTo(name.substring(0, 3)));
  }

  @Test
  void captureSawTheRequests() {
    assertThat(lines).isNotEmpty();
    assertThat(lines).anyMatch(line -> line.contains("\"level\":\"ERROR\""));
  }

  @Test
  void noLogLineCarriesTheKeyTheSecretTheKeyIdTheHashOrTheHeader() {
    List<String> leaks = new ArrayList<>();
    for (String line : lines) {
      for (String sensitive : sensitiveValues()) {
        if (line.contains(sensitive)) {
          leaks.add(line);
        }
      }
      if (line.contains("Bearer") || line.toLowerCase().contains("\"authorization\"")) {
        leaks.add(line);
      }
    }
    assertThat(leaks).isEmpty();
  }

  @Test
  void noErrorResponseEchoesTheKey() {
    responses.forEach((name, response) -> {
      if (response.statusCode() >= 400) {
        for (String sensitive : sensitiveValues()) {
          assertThat(response.body()).as(name).doesNotContain(sensitive);
        }
        assertThat(response.headers().map().toString()).as(name).doesNotContain(valid.secret());
      }
    });
  }

  @Test
  void springSecurityLoggersStayAtInfoOrAbove() {
    SecurityLoggerLevels.assertInfoOrAbove("default");
  }

  /** Chave, segredo, key_id e hash, inteiros e em pedaços, em texto e codificados. */
  private Set<String> sensitiveValues() {
    Set<String> values = new LinkedHashSet<>();
    for (Credential credential : List.of(valid, revoked, f.xOffKey, f.xOrgKey)) {
      String key = credential.key();
      String secret = credential.secret();
      byte[] hash = credential.secretHash();
      values.add(key);
      values.add(URLEncoder.encode(key, StandardCharsets.UTF_8));
      values.add(secret);
      values.add(secret.substring(0, 16));
      values.add(credential.keyId());
      values.add(credential.keyId().substring(0, 16));
      values.add(HexFormat.of().formatHex(hash).substring(0, 16));
      values.add(HexFormat.of().withUpperCase().formatHex(hash).substring(0, 16));
      values.add(Base64.getEncoder().encodeToString(hash).substring(0, 16));
      values.add(Base64.getUrlEncoder().withoutPadding().encodeToString(hash).substring(0, 16));
      values.add(
          Base64.getEncoder()
              .encodeToString(key.getBytes(StandardCharsets.US_ASCII))
              .substring(0, 16));
    }
    return values;
  }

  private void call(
      String name, String method, String path, Map<String, String> headers, String body) {
    if (path.contains(";")) {
      String raw = http.raw(method, path, headerLines(headers));
      responses.put(name, new RawResponse(raw).asResponse());
      return;
    }
    responses.put(name, http.send(method, path, headers, body));
  }

  private static String[] headerLines(Map<String, String> headers) {
    return headers.entrySet().stream()
        .map(entry -> entry.getKey() + ": " + entry.getValue())
        .toArray(String[]::new);
  }

  private static Map<String, String> withAuthorization(
      Map<String, String> headers, Credential credential) {
    Map<String, String> copy = new LinkedHashMap<>(headers);
    copy.put("Authorization", bearer(credential));
    return copy;
  }

  /** Resposta crua, para a requisição que o {@code HttpClient} não monta. */
  private record RawResponse(String text) {

    HttpResponse<String> asResponse() {
      int status = Integer.parseInt(text.substring(9, 12));
      String body = text.substring(text.indexOf("\r\n\r\n") + 4);
      Map<String, List<String>> headers = new LinkedHashMap<>();
      for (String line : text.substring(0, text.indexOf("\r\n\r\n")).split("\r\n")) {
        int colon = line.indexOf(':');
        if (colon > 0) {
          headers
              .computeIfAbsent(line.substring(0, colon), ignored -> new ArrayList<>())
              .add(line.substring(colon + 1).strip());
        }
      }
      return new SimpleResponse(status, body, headers);
    }
  }

  /** {@link HttpResponse} mínima para a resposta crua. */
  private record SimpleResponse(int statusCode, String body, Map<String, List<String>> map)
      implements HttpResponse<String> {

    @Override
    public java.net.http.HttpRequest request() {
      throw new UnsupportedOperationException();
    }

    @Override
    public java.util.Optional<HttpResponse<String>> previousResponse() {
      return java.util.Optional.empty();
    }

    @Override
    public java.net.http.HttpHeaders headers() {
      return java.net.http.HttpHeaders.of(map, (name, value) -> true);
    }

    @Override
    public java.util.Optional<javax.net.ssl.SSLSession> sslSession() {
      return java.util.Optional.empty();
    }

    @Override
    public java.net.URI uri() {
      return java.net.URI.create("http://localhost/");
    }

    @Override
    public java.net.http.HttpClient.Version version() {
      return java.net.http.HttpClient.Version.HTTP_1_1;
    }
  }
}
