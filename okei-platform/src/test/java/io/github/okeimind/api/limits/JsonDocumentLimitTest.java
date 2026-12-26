package io.github.okeimind.api.limits;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.ApiLimits;
import io.github.okeimind.api.ApiProbe;
import io.github.okeimind.api.ApiRole;
import io.github.okeimind.api.RawHttp;
import io.github.okeimind.api.RawHttp.Body;
import io.github.okeimind.api.RawHttp.Response;
import io.github.okeimind.api.RequestBodyLimitFilterOff;
import io.github.okeimind.api.error.AccessErrorResponses;
import io.github.okeimind.api.json.StrictJson;
import io.github.okeimind.shared.RequestId;
import io.github.okeimind.shared.TestEnvironments;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.NestedTestConfiguration;
import org.springframework.test.context.NestedTestConfiguration.EnclosingConfiguration;
import tools.jackson.databind.json.JsonMapper;

/**
 * Segunda barreira do teto de corpo: com o filtro desligado só neste teste, o corpo JSON acima do
 * teto bate no {@code maxDocumentLength} do parser e sai com o mesmo 413 {@code payload_too_large}
 * do filtro, nunca 400 nem 500. O valor do parser e o do filtro vêm da mesma propriedade.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, TestEnvironments.LOOPBACK_ONLY})
@Import({ApiProbe.class, RequestBodyLimitFilterOff.class})
@ApiRole
class JsonDocumentLimitTest {

  private static final int LIMIT = 262_144;
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @LocalServerPort private int port;

  @Autowired private FilterRegistrationBean<RequestBodyLimitFilter> registration;
  @Autowired private StrictJson strict;
  @Autowired private ApiLimits limits;

  private RawHttp http;

  @BeforeEach
  void setUp() {
    http = new RawHttp(port);
    ApiProbe.reset();
  }

  @Test
  void bodyAboveTheLimitHitsTheParserAndGetsTheSame413AsTheFilter() {
    assertThat(registration.isEnabled()).isFalse();
    for (byte[] bytes : List.of(json(LIMIT + 1), json(LIMIT * 4))) {
      Response response = http.exchange(head(bytes.length), Body.of(bytes));

      assertThat(response.status()).as(response.body()).isEqualTo(413);
      assertThat(response.body()).isEqualTo(filterBody(response.header("X-Request-Id")));
      assertThat(ApiProbe.AUTHENTICATIONS.get()).isPositive();
      assertThat(ApiProbe.RECEIVED.get()).isNull();
    }
  }

  @Test
  void bodyAtTheLimitPasses() {
    byte[] body = json(LIMIT);

    Response response = http.exchange(head(body.length), Body.of(body));

    assertThat(response.status()).as(response.body()).isEqualTo(200);
    assertThat(ApiProbe.RECEIVED.get()).isNotNull();
  }

  @Test
  void parserAndFilterLimitsComeFromTheSameProperty() {
    assertThat(limits.maxRequestBody().toBytes()).isEqualTo(LIMIT);
    assertThat(strict.streamReadConstraints().getMaxDocumentLength()).isEqualTo(LIMIT);
    assertThat(registration.getFilter().maxBytes()).isEqualTo(LIMIT);
  }

  /** Com a propriedade trocada, os dois valores mudam juntos. */
  @Nested
  @NestedTestConfiguration(EnclosingConfiguration.OVERRIDE)
  @ApiRole
  @SpringBootTest(
      webEnvironment = WebEnvironment.RANDOM_PORT,
      properties = {
        TestEnvironments.OUTSIDE_LOCAL_MODE,
        TestEnvironments.LOOPBACK_ONLY,
        "okei.api.max-request-body=3KB"
      })
  class AnotherValue {

    @Autowired private FilterRegistrationBean<RequestBodyLimitFilter> registration;
    @Autowired private StrictJson strict;

    @Test
    void bothLimitsFollowTheProperty() {
      assertThat(strict.streamReadConstraints().getMaxDocumentLength()).isEqualTo(3 * 1024);
      assertThat(registration.getFilter().maxBytes()).isEqualTo(3 * 1024);
    }
  }

  /** O 413 que o filtro escreveria para o mesmo request id. */
  private static String filterBody(String requestId) {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setAttribute(RequestId.ATTRIBUTE, requestId);
    return JSON.writeValueAsString(AccessErrorResponses.payloadTooLarge(request).getBody());
  }

  private static byte[] json(int size) {
    String prefix = "{\"name\": \"";
    String suffix = "\"}";
    return (prefix + "a".repeat(size - prefix.length() - suffix.length()) + suffix)
        .getBytes(StandardCharsets.UTF_8);
  }

  private static String head(int contentLength) {
    return "POST /v1/test/probe/drafts HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json"
        + "\r\nAuthorization: "
        + ApiProbe.VALID
        + "\r\nContent-Length: "
        + contentLength;
  }
}
