package io.github.okeimind.api.limits;

import static org.assertj.core.api.Assertions.assertThat;

import archfixtures.unseenbody.api.PreloadedEntityController;
import archfixtures.unseenbody.api.PreloadedStreamController;
import archfixtures.unseenbody.api.UnseenBodyController;
import io.github.okeimind.api.ApiProbe;
import io.github.okeimind.api.ApiRole;
import io.github.okeimind.api.RawHttp;
import io.github.okeimind.api.RawHttp.Body;
import io.github.okeimind.api.RawHttp.Response;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.shared.TestEnvironments;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;

/**
 * Tipo do corpo e corpo indevido em toda a {@code /v1}, pelo servidor real e por soquete cru: o que
 * passa, o que sai 415 e o que sai 400, sempre sem ler o corpo, antes da autenticação e com a mesma
 * resposta para toda credencial. As formas de ler o corpo que a regra de build não alcança recebem
 * aqui o pedido que as faria funcionar.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, TestEnvironments.LOOPBACK_ONLY})
@Import({
  ApiProbe.class,
  UnseenBodyController.class,
  PreloadedStreamController.class,
  PreloadedEntityController.class
})
@ApiRole
class RequestContentTypeTest {

  private static final String DRAFTS = "/v1/test/probe/drafts";
  private static final String UNSEEN = "/v1/test/unseen/";
  private static final String BODYLESS = UNSEEN + "bodyless";
  private static final byte[] DRAFT = ascii("{\"name\": \"a\"}");
  private static final String FORM = "application/x-www-form-urlencoded";

  @LocalServerPort private int port;

  @Autowired private Map<String, FilterRegistrationBean<?>> filters;

  private RawHttp http;

  @BeforeEach
  void setUp() {
    http = new RawHttp(port);
    ApiProbe.reset();
  }

  // Tipo aceito

  @ParameterizedTest
  @ValueSource(
      strings = {
        "application/json",
        "Application/JSON",
        "application/json;charset=utf-8",
        "application/json; charset=UTF-8",
        "application/json; Charset=\"Utf-8\"",
        "application/json ; charset=utf-8"
      })
  void jsonWithoutAParameterOrInUtf8IsAccepted(String type) {
    Response response = send("POST", DRAFTS, type, DRAFT);

    assertThat(response.status()).as(response.body()).isEqualTo(200);
    assertThat(ApiProbe.RECEIVED.get()).isNotNull();
  }

  // Tipo recusado

  @ParameterizedTest
  @ValueSource(
      strings = {
        "application/json; charset=latin1",
        "application/json; charset=ISO-8859-1",
        "application/json; charset=UTF-16",
        "application/json; charset=utf-8; profile=x",
        "application/json; charset=utf-8, text/plain",
        "application/json; profile=x",
        "application/json; charset='utf-8'",
        "application/json;",
        "application/jsonx",
        "application/vnd.x+json",
        "application/merge-patch+json",
        FORM,
        "multipart/form-data; boundary=B",
        "text/plain",
        "text/plain; charset=utf-8",
        "application/octet-stream",
        "*/*",
        "json",
        ""
      })
  void anyOtherTypeIsUnsupportedWithoutReadingTheBody(String type) {
    assertRefused(send("POST", DRAFTS, type, DRAFT), 415, "unsupported_media_type");
    assertRefused(sendChunked("POST", DRAFTS, type, DRAFT), 415, "unsupported_media_type");
  }

  @Test
  void bodyWithoutATypeOrWithTwoIsUnsupported() {
    assertRefused(send("POST", DRAFTS, null, DRAFT), 415, "unsupported_media_type");
    assertRefused(sendChunked("POST", DRAFTS, null, DRAFT), 415, "unsupported_media_type");
    assertRefused(
        send("POST", DRAFTS, "application/json\r\nContent-Type: " + FORM, DRAFT),
        415,
        "unsupported_media_type");
  }

  @ParameterizedTest
  @ValueSource(strings = {"POST", "PUT", "PATCH", "OPTIONS"})
  void everyMethodThatTakesABodyHasItsTypeChecked(String method) {
    assertRefused(send(method, DRAFTS, FORM, DRAFT), 415, "unsupported_media_type");
    assertRefused(send(method, "/v1/does-not-exist", FORM, DRAFT), 415, "unsupported_media_type");
  }

  /** O tipo vem antes do teto: o corpo grande de outro tipo não chega a ser contado. */
  @Test
  void typeComesBeforeTheLimit() {
    long above = 262_145;

    assertRefused(
        http.exchange(head("POST", DRAFTS, FORM, "Content-Length: " + above), Body.none()),
        415,
        "unsupported_media_type");
    assertRefused(
        http.exchange(
            head("POST", DRAFTS, FORM, "Transfer-Encoding: chunked"),
            Body.chunked(above, 8_192, (byte) 'a')),
        415,
        "unsupported_media_type");
    assertThat(
            http.exchange(
                    head("POST", DRAFTS, "application/json", "Content-Length: " + above),
                    Body.none())
                .status())
        .isEqualTo(413);
  }

  // O que conta como corpo

  @Test
  void withoutABodyTheTypeIsNotChecked() {
    assertThat(send("POST", BODYLESS, "text/plain", new byte[0]).status()).isEqualTo(200);
    assertThat(http.exchange(head("POST", BODYLESS, FORM, null), Body.none()).status())
        .isEqualTo(200);
    assertThat(
            http.exchange(head("GET", "/v1/test/probe/number?value=1", FORM, null), Body.none())
                .status())
        .isEqualTo(200);
  }

  /** O corpo em pedaços conta como corpo mesmo vazio, no filtro e na rota. */
  @Test
  void emptyChunkedBodyCountsAsABody() {
    byte[] empty = new byte[0];

    assertRefused(sendChunked("POST", DRAFTS, null, empty), 415, "unsupported_media_type");
    assertRefused(
        sendChunked("GET", "/v1/test/probe/number?value=1", "application/json", empty),
        400,
        "bad_request");
    assertThat(sendChunked("POST", DRAFTS, "application/json", empty).status()).isEqualTo(400);
    assertThat(sendChunked("POST", BODYLESS, "application/json", empty).status()).isEqualTo(400);
  }

  @ParameterizedTest
  @ValueSource(strings = {"GET", "HEAD", "DELETE"})
  void bodyInAMethodWithoutOneIsABadRequest(String method) {
    for (Response response :
        List.of(
            send(method, DRAFTS, "application/json", DRAFT),
            send(method, DRAFTS, FORM, DRAFT),
            sendChunked(method, DRAFTS, "application/json", DRAFT))) {
      if (method.equals("HEAD")) {
        assertThat(response.status()).isEqualTo(400);
      } else {
        assertRefused(response, 400, "bad_request");
      }
      assertThat(ApiProbe.AUTHENTICATIONS).hasValue(0);
    }
  }

  // Corpo em operação que não o declara

  @Test
  void bodyInAnOperationThatDoesNotDeclareOneIsABadRequest() {
    Response declared = send("POST", BODYLESS, "application/json", DRAFT);
    Response chunked = sendChunked("POST", BODYLESS, "application/json", DRAFT);

    for (Response response : List.of(declared, chunked)) {
      assertError(response, 400, "bad_request");
    }
    assertThat(send("POST", BODYLESS, "application/json", new byte[0]).body()).isEqualTo("ok");
  }

  // As formas de ler o corpo que o método não declara

  /** Rota, tipo que a faria funcionar e corpo. */
  private record Form(String path, String type, byte[] body) {}

  private static Stream<Form> forms() {
    byte[] form = ascii("title=a&other=b");
    byte[] file =
        ascii(
            "--B\r\nContent-Disposition: form-data; name=\"f\"; filename=\"a\"\r\n\r\nx\r\n--B--\r\n");
    return Stream.of(
        new Form("converter", "text/plain", form),
        new Form("server-request", "text/plain", form),
        new Form("preloaded-stream", "text/plain", form),
        new Form("preloaded-entity", "text/plain", form),
        new Form("caching", FORM, form),
        new Form("form-map", FORM, form),
        new Form("form-plain-map", FORM, form),
        new Form("form-one", FORM, form),
        new Form("parameter", FORM, form),
        new Form("multipart", "multipart/form-data; boundary=B", file));
  }

  @Test
  void bodyReadBehindTheDeclarationNeverReachesTheController() {
    List<@Nullable String> credentials = Arrays.asList(ApiProbe.VALID, ApiProbe.REVOKED, null);
    forms()
        .forEach(form -> {
          String path = UNSEEN + form.path();
          List<Response> refused =
              credentials.stream()
                  .map(credential -> send("POST", path, form.type(), form.body(), credential))
                  .toList();

          refused.forEach(response -> assertRefused(response, 415, "unsupported_media_type"));
          assertThat(refused.stream().map(Response::bodyWithoutRequestId).distinct()).hasSize(1);
          assertThat(refused.stream().map(Response::headersWithoutVaryingOnes).distinct())
              .hasSize(1);
          // Com o tipo certo, a operação não declara corpo.
          assertThat(send("POST", path, "application/json", form.body()).status())
              .as(path)
              .isEqualTo(400);
        });
  }

  // Conexão, log e posição

  /**
   * O corpo recusado não foi lido. Se a conexão seguisse aberta, ele seria tomado pela requisição
   * seguinte: aqui o corpo é outra requisição, e a conexão fecha com uma resposta só.
   */
  @Test
  void unreadBodyNeverBecomesTheNextRequest() throws Exception {
    String hidden =
        "GET /v1/test/probe/number?value=1 HTTP/1.1\r\nHost: localhost\r\nAuthorization: "
            + ApiProbe.VALID
            + "\r\n\r\n";
    String length = "Content-Length: " + hidden.length();
    String chunked = "Transfer-Encoding: chunked";
    String chunk = Integer.toHexString(hidden.length()) + "\r\n" + hidden + "\r\n0\r\n\r\n";

    assertThat(answers(head("POST", DRAFTS, FORM, length) + "\r\n\r\n" + hidden, hidden))
        .containsExactly("415");
    assertThat(answers(head("POST", DRAFTS, FORM, chunked) + "\r\n\r\n" + chunk, hidden))
        .containsExactly("415");
    assertThat(answers(head("GET", DRAFTS, FORM, length) + "\r\n\r\n" + hidden, hidden))
        .containsExactly("400");
    assertThat(ApiProbe.AUTHENTICATIONS).hasValue(0);
  }

  @Test
  void refusalWritesNothingToTheLog() {
    send("POST", DRAFTS, FORM, DRAFT);
    try (CapturedLogs logs = CapturedLogs.start()) {
      send("POST", DRAFTS, FORM, DRAFT);
      send("GET", DRAFTS, FORM, DRAFT);
      send("POST", BODYLESS, "application/json", DRAFT);

      assertThat(logs.lines()).isEmpty();
    }
  }

  /** Caminho sem rota: 404 em todo método, e a URL, que pode levar um token, fora do log. */
  @Test
  void pathWithoutARouteIsNotFoundAndStaysOutOfTheLog() {
    String token = "t" + UUID.randomUUID();
    try (CapturedLogs logs = CapturedLogs.start()) {
      for (String method : List.of("GET", "POST", "PUT", "DELETE")) {
        Response response =
            http.exchange(head(method, "/v1/missing/" + token, null, null), Body.none());

        assertThat(response.status()).as(method).isEqualTo(404);
        assertThat(response.json().get("error").get("code").asString()).isEqualTo("not_found");
      }
      assertThat(String.join("", logs.lines())).doesNotContain(token);
    }
  }

  /**
   * Antes do filtro só rodam o request id e a métrica do Spring, que não leem o corpo: a admissão,
   * o limite por credencial e a idempotência não veem a requisição recusada.
   */
  @Test
  void admissionAndCredentialLimitComeAfterTheFilter() {
    assertThat(
            filters.entrySet().stream()
                .filter(entry -> entry.getValue().getOrder() < RequestBodyLimitConfiguration.ORDER)
                .map(Map.Entry::getKey))
        .containsExactlyInAnyOrder(
            "requestIdFilter", "webMvcObservationFilter", "bodyBytesCounter");
    assertThat(filters.get("requestBodyLimitFilter").getOrder())
        .isEqualTo(RequestBodyLimitConfiguration.ORDER);
  }

  // Apoio

  private Response send(String method, String path, @Nullable String type, byte[] body) {
    return send(method, path, type, body, ApiProbe.VALID);
  }

  private Response send(
      String method, String path, @Nullable String type, byte[] body, @Nullable String credential) {
    ApiProbe.reset();
    return http.exchange(
        head(method, path, type, "Content-Length: " + body.length, credential), Body.of(body));
  }

  private Response sendChunked(String method, String path, @Nullable String type, byte[] body) {
    ApiProbe.reset();
    return http.exchange(
        head(method, path, type, "Transfer-Encoding: chunked"), Body.chunked(body, 8_192));
  }

  private static String head(
      String method, String path, @Nullable String type, @Nullable String framing) {
    return head(method, path, type, framing, ApiProbe.VALID);
  }

  private static String head(
      String method,
      String path,
      @Nullable String type,
      @Nullable String framing,
      @Nullable String credential) {
    return Stream.of(
            method + " " + path + " HTTP/1.1",
            "Host: localhost",
            type == null ? null : "Content-Type: " + type,
            framing,
            credential == null ? null : "Authorization: " + credential)
        .filter(line -> line != null)
        .collect(Collectors.joining("\r\n"));
  }

  /**
   * Recusa do filtro: o erro do contrato, sem byte lido, sem autenticação e com a conexão fechada.
   */
  private static void assertRefused(Response response, int status, String code) {
    assertError(response, status, code);
    assertThat(ApiProbe.BYTES_READ).hasValue(0);
    assertThat(ApiProbe.AUTHENTICATIONS).hasValue(0);
  }

  private static void assertError(Response response, int status, String code) {
    assertThat(response.status()).as(response.body()).isEqualTo(status);
    assertThat(response.header("Connection")).isEqualTo("close");
    assertThat(response.header("Content-Type")).isEqualTo("application/json");
    JsonNode body = response.json();
    assertThat(body.get("error").get("code").asString()).isEqualTo(code);
    assertThat(body.get("error").get("fields")).isEmpty();
    assertThat(body.get("request_id").asString()).isEqualTo(response.header("X-Request-Id"));
  }

  /**
   * Status das respostas a {@code first} e, na mesma conexão e depois da primeira, a {@code next}.
   */
  private List<String> answers(String first, String next) throws IOException {
    StringBuilder received = new StringBuilder();
    try (Socket socket = new Socket("localhost", port)) {
      socket.setSoTimeout(10_000);
      InputStream in = socket.getInputStream();
      socket.getOutputStream().write(ascii(first));
      int value;
      while (!received.toString().matches("(?s).*\"request_id\":\"[^\"]+\"}")
          && (value = in.read()) >= 0) {
        received.append((char) value);
      }
      try {
        socket.getOutputStream().write(ascii(next));
        while ((value = in.read()) >= 0) {
          received.append((char) value);
        }
      } catch (SocketException closed) {
        // O servidor já fechou a conexão.
      }
    }
    return Pattern.compile("HTTP/1\\.1 ([0-9]{3})")
        .matcher(received)
        .results()
        .map(match -> match.group(1))
        .toList();
  }

  private static byte[] ascii(String text) {
    return text.getBytes(StandardCharsets.ISO_8859_1);
  }
}
