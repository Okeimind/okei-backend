package io.github.okeimind.shared;

import static io.github.okeimind.shared.HttpCalls.json;
import static io.github.okeimind.shared.HttpCalls.requestIdHeader;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.TestRoutesSecurity;
import io.github.okeimind.ops.logging.LogTestData;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, TestEnvironments.LOOPBACK_ONLY})
@Import({KernelTestController.class, TestRoutesSecurity.class})
class RequestIdFilterTest {

  @LocalServerPort private int port;

  @Autowired private Clock clock;

  private HttpCalls http;

  @BeforeEach
  void setUp() {
    http = new HttpCalls(port);
  }

  @Test
  void productionClockIsTheSystemClockInUtc() {
    assertThat(clock).isEqualTo(Clock.systemUTC());
  }

  @Test
  void receivedRequestIdComesBackUnchanged() {
    String received = UUID.randomUUID().toString();

    HttpResponse<String> response = http.get("/test/kernel/ok", Map.of(RequestId.HEADER, received));

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(requestIdHeader(response)).isEqualTo(received);
  }

  @Test
  void missingRequestIdIsGeneratedAsUuidV7() {
    HttpResponse<String> response = http.get("/test/kernel/ok");

    assertThat(UUID.fromString(requestIdHeader(response)).version()).isEqualTo(7);
  }

  @Test
  void requestIdIsInTheMdcWhileTheRequestRuns() {
    HttpResponse<String> response = http.get("/test/kernel/ok");

    assertThat(json(response).get("mdc_request_id").asString())
        .isEqualTo(requestIdHeader(response));
    assertThat(MDC.get(RequestId.MDC_KEY)).isNull();
  }

  @Test
  void receivedUppercaseUuidIsKeptAsReceived() {
    String id = UUID.randomUUID().toString().toUpperCase(Locale.ROOT);

    HttpResponse<String> response = http.get("/test/kernel/ok", Map.of(RequestId.HEADER, id));

    assertThat(requestIdHeader(response)).isEqualTo(id);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "abc def",
        "id;drop",
        "id%0Aforged",
        "{json}",
        "ação",
        " ",
        "client-id_1.A",
        "123456",
        "0190f3c27a1b7c008000000000000000"
      })
  void receivedRequestIdThatIsNotAUuidIsReplaced(String received) {
    HttpResponse<String> response = http.get("/test/kernel/ok", Map.of(RequestId.HEADER, received));

    String id = requestIdHeader(response);
    assertThat(id).isNotEqualTo(received);
    assertThat(UUID.fromString(id).version()).isEqualTo(7);
  }

  @Test
  void receivedTokenOrSecretIsReplaced() {
    for (String received : List.of(LogTestData.linkToken(), LogTestData.credentialSecret())) {
      HttpResponse<String> response =
          http.get("/test/kernel/ok", Map.of(RequestId.HEADER, received));

      String id = requestIdHeader(response);
      assertThat(id).isNotEqualTo(received);
      assertThat(UUID.fromString(id).version()).isEqualTo(7);
    }
  }

  static Stream<Arguments> errorResponses() {
    return Stream.of(
        Arguments.of("validation (422)", "/test/kernel/search", 422),
        Arguments.of("domain error (409)", "/test/kernel/conflict", 409),
        Arguments.of("unexpected exception (500)", "/test/kernel/boom", 500),
        Arguments.of("unknown route (404)", "/no/such/route", 404),
        Arguments.of("container error page (503)", "/test/kernel/container-error/503", 503),
        Arguments.of("container error page (404)", "/test/kernel/container-error/404", 404));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("errorResponses")
  void errorResponseCarriesTheReceivedRequestIdInHeaderAndBody(
      String name, String path, int status) {
    String received = UUID.randomUUID().toString();

    HttpResponse<String> response = http.get(path, Map.of(RequestId.HEADER, received));

    assertThat(response.statusCode()).isEqualTo(status);
    assertThat(requestIdHeader(response)).isEqualTo(received);
    assertThat(json(response).get("request_id").asString()).isEqualTo(received);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("errorResponses")
  void errorResponseWithGeneratedRequestIdRepeatsItInTheBody(String name, String path, int status) {
    HttpResponse<String> response = http.get(path);

    assertThat(response.statusCode()).isEqualTo(status);
    assertThat(json(response).get("request_id").asString()).isEqualTo(requestIdHeader(response));
  }

  @Test
  void healthResponseAlsoCarriesTheRequestId() {
    HttpResponse<String> response = http.get("/actuator/health");

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(UUID.fromString(requestIdHeader(response)).version()).isEqualTo(7);
  }
}
