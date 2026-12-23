package io.github.okeimind.api.limits;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.ApiProbe;
import io.github.okeimind.api.ApiRole;
import io.github.okeimind.api.RawHttp;
import io.github.okeimind.api.RawHttp.Body;
import io.github.okeimind.api.RawHttp.Response;
import io.github.okeimind.api.contract.OpenApiContract;
import io.github.okeimind.api.json.StrictJson;
import io.github.okeimind.shared.TestEnvironments;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;

/**
 * Teto de corpo de 256 KiB em toda a {@code /v1}, pelo servidor real numa porta livre e por soquete
 * cru: {@code Content-Length} acima do teto sem enviar o corpo, corpo em pedaços sem {@code
 * Content-Length}, fronteira exata, {@code Content-Length} que mente, 413 antes da autenticação e
 * igual para toda credencial, todos os métodos e caminhos da {@code /v1}, corpo comprimido e
 * aninhamento profundo. Os corpos grandes são gerados em fluxo.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = TestEnvironments.OUTSIDE_LOCAL_MODE)
@Import(ApiProbe.class)
@ApiRole
class RequestBodyLimitTest {

  /** Teto padrão: 256 KiB. */
  private static final int LIMIT = 262_144;

  private static final long FIFTY_MB = 50L * 1024 * 1024;

  /**
   * Operações fora do teto, de envio binário, com o teto próprio delas. Lista literal, conferida
   * contra o contrato e contra o filtro.
   */
  private static final List<String> BINARY_UPLOADS = List.of();

  private static final String DRAFTS = "/v1/test/probe/drafts";

  @LocalServerPort private int port;

  @Autowired private FilterRegistrationBean<RequestBodyLimitFilter> registration;

  private RawHttp http;
  private final String canary = "canario" + UUID.randomUUID().toString().replace("-", "");

  @BeforeEach
  void setUp() {
    http = new RawHttp(port);
    ApiProbe.reset();
  }

  @Test
  void theLimitIsTheDefaultOf256KiB() {
    assertThat(registration.getFilter().maxBytes()).isEqualTo(LIMIT);
    assertThat(registration.getUrlPatterns()).containsExactly("/v1/*");
  }

  // (a) Content-Length acima do teto

  @Test
  void contentLengthAboveTheLimitIsRefusedWithoutReadingTheBody() {
    for (long declared : List.of((long) LIMIT + 1, FIFTY_MB)) {
      ApiProbe.reset();

      Response response = http.exchange(post(DRAFTS, ApiProbe.VALID, declared), Body.none());

      assertPayloadTooLarge(response);
      assertThat(ApiProbe.BYTES_READ.get()).as("bytes read with %d", declared).isZero();
      assertThat(ApiProbe.AUTHENTICATIONS.get()).isZero();
    }
  }

  @Test
  void contentLengthAtTheLimitPassesToAuthentication() {
    byte[] body = json(LIMIT);

    Response anonymous = http.exchange(post(DRAFTS, null, body.length), Body.of(body));
    Response authenticated =
        http.exchange(post(DRAFTS, ApiProbe.VALID, body.length), Body.of(body));

    assertThat(anonymous.status()).isEqualTo(401);
    assertThat(authenticated.status()).as(authenticated.body()).isEqualTo(200);
    assertThat(ApiProbe.RECEIVED.get()).isNotNull();
    assertThat(ApiProbe.BYTES_READ.get()).isEqualTo(LIMIT);
  }

  // (b) Corpo em pedaços, sem Content-Length

  @Test
  void chunkedBodyAboveTheLimitIsRefusedAfterReadingAtMostOneChunkMore() {
    Response small =
        http.exchange(chunked(DRAFTS, ApiProbe.VALID), Body.chunked(LIMIT + 1, 8_192, (byte) 'a'));
    long smallRead = ApiProbe.BYTES_READ.get();
    ApiProbe.reset();
    Response large =
        http.exchange(chunked(DRAFTS, ApiProbe.VALID), Body.chunked(FIFTY_MB, 65_536, (byte) 'a'));
    long largeRead = ApiProbe.BYTES_READ.get();

    assertPayloadTooLarge(small);
    assertPayloadTooLarge(large);
    assertThat(smallRead).isGreaterThan(LIMIT).isLessThanOrEqualTo(LIMIT + 8_192);
    assertThat(largeRead).isGreaterThan(LIMIT).isLessThanOrEqualTo(LIMIT + 65_536);
    assertThat(ApiProbe.AUTHENTICATIONS.get()).isZero();
  }

  @Test
  void chunkedBodyAtTheLimitPassesToAuthentication() {
    byte[] body = json(LIMIT);

    Response anonymous = http.exchange(chunked(DRAFTS, null), Body.chunked(body, 8_192));
    Response authenticated =
        http.exchange(chunked(DRAFTS, ApiProbe.VALID), Body.chunked(body, 8_192));

    assertThat(anonymous.status()).isEqualTo(401);
    assertThat(authenticated.status()).as(authenticated.body()).isEqualTo(200);
    assertThat(ApiProbe.RECEIVED.get()).isNotNull();
  }

  // Content-Length que mente

  @Test
  void contentLengthBelowTheBodyReadsOnlyTheDeclaredBytes() {
    byte[] body = json(300_000);

    Response response = http.exchange(post(DRAFTS, ApiProbe.VALID, 100), Body.of(body));

    assertThat(response.status()).as(response.head() + response.body()).isEqualTo(400);
    assertThat(response.json().get("error").get("code").asString()).isEqualTo("bad_request");
    assertThat(ApiProbe.BYTES_READ.get()).isEqualTo(100);
    assertThat(ApiProbe.RECEIVED.get()).isNull();
  }

  @Test
  void contentLengthAboveTheBodyNeverAcceptsTheShortBody() {
    byte[] body = "{\"name\": \"a\"}".getBytes(StandardCharsets.UTF_8);

    Response above = http.exchange(post(DRAFTS, ApiProbe.VALID, LIMIT + 1), Body.of(body));
    Response within = http.exchangeAndHalfClose(post(DRAFTS, ApiProbe.VALID, 1_000), body);

    assertPayloadTooLarge(above);
    assertThat(within.status()).isBetween(400, 499);
    assertThat(ApiProbe.RECEIVED.get()).isNull();
  }

  // (c) Antes da autenticação, igual para toda credencial e sem eco

  @Test
  void refusalComesBeforeAuthenticationAndIsTheSameForEveryCredential() {
    Map<String, String> credentials = new LinkedHashMap<>();
    credentials.put("no credential", null);
    credentials.put("malformed", "Bearer " + canary);
    credentials.put("valid", ApiProbe.VALID);
    credentials.put("revoked", ApiProbe.REVOKED);
    credentials.put("other environment", ApiProbe.OTHER_ENVIRONMENT);
    byte[] body =
        ("{\"name\": \"" + canary + "a".repeat(LIMIT) + "\"}").getBytes(StandardCharsets.UTF_8);

    List<Response> responses = new ArrayList<>();
    credentials.forEach((name, authorization) -> {
      responses.add(http.exchange(post(DRAFTS, authorization, body.length), Body.of(body)));
      responses.add(http.exchange(chunked(DRAFTS, authorization), Body.chunked(body, 8_192)));
    });

    Response reference = responses.getFirst();
    for (Response response : responses) {
      assertPayloadTooLarge(response);
      assertThat(response.bodyWithoutRequestId()).isEqualTo(reference.bodyWithoutRequestId());
      assertThat(response.headersWithoutVaryingOnes())
          .isEqualTo(reference.headersWithoutVaryingOnes());
      assertThat(response.header("WWW-Authenticate")).isNull();
      assertThat(response.head() + response.body())
          .doesNotContain(
              canary,
              ApiProbe.VALID.substring(7),
              ApiProbe.REVOKED.substring(7),
              ApiProbe.OTHER_ENVIRONMENT.substring(7),
              "Bearer");
    }
    assertThat(ApiProbe.AUTHENTICATIONS.get()).isZero();
  }

  @Test
  void headerThatTheFirewallRefusesDoesNotTakeThePlaceOfThe413() {
    String head = post(DRAFTS, ApiProbe.VALID, LIMIT + 1L) + "\r\nX-Probe: a\u0085b";
    Response declared = http.exchange(head, Body.none());
    Response chunked =
        http.exchange(
            chunked(DRAFTS, ApiProbe.VALID) + "\r\nX-Probe: a\u0085b",
            Body.chunked(LIMIT + 1, 8_192, (byte) 'a'));

    assertPayloadTooLarge(declared);
    assertPayloadTooLarge(chunked);
    assertThat(ApiProbe.AUTHENTICATIONS.get()).isZero();
  }

  // (d) Toda a /v1

  @Test
  void everyMethodAndEveryPathUnderTheApiIsCovered() {
    List<String> targets =
        List.of(
            "POST " + DRAFTS,
            "PUT " + DRAFTS,
            "PATCH " + DRAFTS,
            "DELETE " + DRAFTS,
            "POST /v1/test/probe/map",
            "GET /v1/test/probe/number?value=1",
            "POST /v1/does-not-exist",
            "POST /v1");
    for (String target : targets) {
      String[] parts = target.split(" ");
      Response declared =
          http.exchange(request(parts[0], parts[1], ApiProbe.VALID, LIMIT + 1L), Body.none());
      Response chunked =
          http.exchange(
              request(parts[0], parts[1], ApiProbe.VALID, -1),
              Body.chunked(LIMIT + 1, 8_192, (byte) 'a'));

      assertThat(declared.status()).as(target).isEqualTo(413);
      assertThat(chunked.status()).as(target).isEqualTo(413);
    }
    assertThat(ApiProbe.AUTHENTICATIONS.get()).isZero();
  }

  @Test
  void bodyOutsideTheApiIsNotCountedByThisFilter() {
    Response outside =
        http.exchange(request("POST", "/actuator/health", null, LIMIT + 1L), Body.none());

    assertThat(outside.status()).isEqualTo(404);
  }

  @Test
  void binaryUploadExceptionsMatchTheContractAndTheFilter() {
    OpenApiContract contract = OpenApiContract.load();

    assertThat(RequestBodyLimitFilter.BINARY_UPLOADS).isEqualTo(BINARY_UPLOADS);
    assertThat(exceptionProblems(contract, BINARY_UPLOADS)).isEmpty();
  }

  @Test
  void jsonOperationInTheExceptionsOrBinaryOperationOutsideThemFails() {
    OpenApiContract contract = OpenApiContract.load();
    OpenApiContract binary = contract.copy();
    ((tools.jackson.databind.node.ObjectNode)
            binary.root().at("/paths/~1files/post/requestBody/content"))
        .putObject("application/pdf");

    assertThat(exceptionProblems(contract, List.of("POST /v1/envelopes")))
        .contains("JSON operation in the exceptions: POST /v1/envelopes");
    assertThat(exceptionProblems(binary, BINARY_UPLOADS))
        .contains("binary upload outside the exceptions: POST /v1/files");
  }

  // Corpo comprimido e aninhamento profundo

  @Test
  void compressedBodyIsNotDecompressed() throws IOException {
    ByteArrayOutputStream compressed = new ByteArrayOutputStream();
    try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
      byte[] zeros = new byte[1 << 20];
      gzip.write("{\"name\": \"".getBytes(StandardCharsets.UTF_8));
      for (int index = 0; index < 100; index++) {
        gzip.write(zeros);
      }
    }
    byte[] bomb = compressed.toByteArray();

    Response response =
        http.exchange(
            post(DRAFTS, ApiProbe.VALID, bomb.length) + "\r\nContent-Encoding: gzip",
            Body.of(bomb));

    assertThat(bomb.length).isLessThan(LIMIT);
    assertThat(response.status()).isEqualTo(400);
    assertThat(ApiProbe.BYTES_READ.get()).isLessThanOrEqualTo(bomb.length);
    assertThat(ApiProbe.RECEIVED.get()).isNull();
  }

  @Test
  void deepNestingIsABadRequestAndNotAServerError() {
    String arrays = "[".repeat(100_000);
    String objects = "{\"a\":".repeat(40_000);
    for (String body : List.of(arrays, objects, "{\"items\": " + arrays)) {
      byte[] bytes = body.getBytes(StandardCharsets.UTF_8);

      Response response =
          http.exchange(post("/v1/test/probe/map", ApiProbe.VALID, bytes.length), Body.of(bytes));

      assertThat(bytes.length).isLessThan(LIMIT);
      assertThat(response.status()).as(response.head() + response.body()).isEqualTo(400);
      assertThat(response.json().get("error").get("code").asString())
          .as(response.body())
          .isEqualTo("bad_request");
    }
  }

  /**
   * Fronteira do teto de aninhamento pelo servidor real: no teto o corpo é lido, e um nível acima
   * sai 400. Com o teto padrão do Jackson 3 (500), o corpo de 450 níveis saía 500 no Linux x86_64.
   */
  @Test
  void nestingAtTheCeilingIsReadAndOneLevelMoreIsABadRequest() {
    int ceiling = StrictJson.MAX_NESTING_DEPTH;
    for (int depth : List.of(ceiling, ceiling + 1)) {
      ApiProbe.reset();
      byte[] bytes =
          ("{\"a\":".repeat(depth) + "1" + "}".repeat(depth)).getBytes(StandardCharsets.UTF_8);

      Response response =
          http.exchange(post("/v1/test/probe/map", ApiProbe.VALID, bytes.length), Body.of(bytes));

      if (depth == ceiling) {
        assertThat(response.status()).as(response.head() + response.body()).isEqualTo(200);
        assertThat(ApiProbe.RECEIVED.get()).isNotNull();
      } else {
        assertThat(response.status()).as(response.head() + response.body()).isEqualTo(400);
        assertThat(response.json().get("error").get("code").asString()).isEqualTo("bad_request");
        assertThat(ApiProbe.RECEIVED.get()).isNull();
      }
    }
  }

  /**
   * O mesmo teto quando o charset não é Unicode: o conversor decodifica o corpo em texto e o {@code
   * StrictJson} lê por um {@link java.io.Reader}, com outro parser. No teto o corpo é lido, e um
   * nível acima sai 400.
   */
  @Test
  void nestingCeilingAlsoHoldsWhenTheBodyIsReadAsText() {
    int ceiling = StrictJson.MAX_NESTING_DEPTH;
    for (int depth : List.of(ceiling, ceiling + 1)) {
      ApiProbe.reset();
      byte[] bytes =
          ("{\"a\":".repeat(depth) + "1" + "}".repeat(depth)).getBytes(StandardCharsets.ISO_8859_1);
      String head =
          post("/v1/test/probe/map", ApiProbe.VALID, bytes.length)
              .replace(
                  "Content-Type: application/json",
                  "Content-Type: application/json; charset=ISO-8859-1");

      Response response = http.exchange(head, Body.of(bytes));

      if (depth == ceiling) {
        assertThat(response.status()).as(response.head() + response.body()).isEqualTo(200);
        assertThat(ApiProbe.RECEIVED.get()).isNotNull();
      } else {
        assertThat(response.status()).as(response.head() + response.body()).isEqualTo(400);
        assertThat(response.json().get("error").get("code").asString()).isEqualTo("bad_request");
        assertThat(ApiProbe.RECEIVED.get()).isNull();
      }
    }
  }

  // Apoio

  /**
   * Problemas da lista de exceções contra o contrato: operação com corpo que não é JSON fora da
   * lista, e operação da lista que não é envio binário do contrato.
   */
  static List<String> exceptionProblems(OpenApiContract contract, List<String> exceptions) {
    Set<String> binary = new TreeSet<>();
    Set<String> json = new TreeSet<>();
    for (OpenApiContract.Operation operation : contract.operations()) {
      JsonNode content = contract.resolve(operation.node().path("requestBody")).path("content");
      String name = operation.method() + " " + operation.route();
      for (String mediaType : content.propertyNames()) {
        (mediaType.equals("application/json") ? json : binary).add(name);
      }
    }
    List<String> problems = new ArrayList<>();
    binary.stream()
        .filter(name -> !exceptions.contains(name))
        .forEach(name -> problems.add("binary upload outside the exceptions: " + name));
    exceptions.stream()
        .filter(name -> !binary.contains(name))
        .forEach(name ->
            problems.add(
                (json.contains(name)
                        ? "JSON operation in the exceptions: "
                        : "not a contract upload: ")
                    + name));
    return problems;
  }

  private static void assertPayloadTooLarge(Response response) {
    assertThat(response.status()).as(response.body()).isEqualTo(413);
    assertThat(response.header("Content-Type")).isEqualTo("application/json");
    assertThat(response.header("Server")).isNull();
    JsonNode body = response.json();
    assertThat(body.get("error").get("code").asString()).isEqualTo("payload_too_large");
    assertThat(body.get("error").get("fields")).isEmpty();
    assertThat(body.get("error").has("fields_truncated")).isFalse();
    assertThat(body.get("request_id").asString()).isEqualTo(response.header("X-Request-Id"));
  }

  /** Corpo JSON válido do rascunho com exatamente {@code size} bytes. */
  private static byte[] json(int size) {
    String prefix = "{\"name\": \"";
    String suffix = "\"}";
    return (prefix + "a".repeat(size - prefix.length() - suffix.length()) + suffix)
        .getBytes(StandardCharsets.UTF_8);
  }

  private static String post(String path, String authorization, long contentLength) {
    return request("POST", path, authorization, contentLength);
  }

  private static String chunked(String path, String authorization) {
    return request("POST", path, authorization, -1);
  }

  private static String request(
      String method, String path, String authorization, long contentLength) {
    StringBuilder head =
        new StringBuilder(method)
            .append(' ')
            .append(path)
            .append(" HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json");
    if (authorization != null) {
      head.append("\r\nAuthorization: ").append(authorization);
    }
    head.append(
        contentLength < 0
            ? "\r\nTransfer-Encoding: chunked"
            : "\r\nContent-Length: " + contentLength);
    return head.toString();
  }
}
