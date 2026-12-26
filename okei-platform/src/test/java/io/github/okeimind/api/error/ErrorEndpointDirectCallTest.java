package io.github.okeimind.api.error;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.TestRoutesSecurity;
import io.github.okeimind.shared.TestEnvironments;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.servlet.Filter;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * O caminho de erro do container chamado direto pelo cliente responde 404 {@code not_found} no
 * modelo de erro, em qualquer método, e não conta como erro de servidor. O {@code sendError} com
 * status abaixo de 400 também sai 404, e o {@code sendError(500)} e a exceção lançada num filtro
 * continuam saindo 500 {@code internal_error} pelo mesmo caminho.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {
      TestEnvironments.OUTSIDE_LOCAL_MODE,
      TestEnvironments.LOOPBACK_ONLY,
      "management.defaults.metrics.export.enabled=true",
      "management.simple.metrics.export.enabled=true"
    })
@Import({
  ErrorEndpointTestController.class,
  TestRoutesSecurity.class,
  ErrorEndpointDirectCallTest.FailingFilter.class
})
class ErrorEndpointDirectCallTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String FAILING_PATH = "/test/error-endpoint/filter-failure";

  @LocalServerPort private int port;

  @Autowired private WebApplicationContext context;

  @Autowired private MeterRegistry meters;

  @TestConfiguration(proxyBeanMethods = false)
  static class FailingFilter {
    @Bean
    FilterRegistrationBean<Filter> errorEndpointFailingFilter() {
      FilterRegistrationBean<Filter> registration =
          new FilterRegistrationBean<>((request, response, chain) -> {
            throw new IllegalStateException("failure in a test filter");
          });
      registration.addUrlPatterns(FAILING_PATH);
      return registration;
    }
  }

  @Test
  void directCallInEveryMethodIsNotFoundAndNotAServerError() {
    long serverErrorsBefore = serverErrors();

    for (String method : List.of("GET", "POST", "PUT", "DELETE", "OPTIONS")) {
      HttpResponse<String> response = send(method, "/error");

      assertThat(response.statusCode()).as(method).isEqualTo(404);
      JsonNode body = JSON.readTree(response.body());
      assertThat(body.get("error").get("code").asString()).as(method).isEqualTo("not_found");
      assertThat(body.get("request_id").asString())
          .as(method)
          .isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
    }
    HttpResponse<String> head = send("HEAD", "/error");
    assertThat(head.statusCode()).isEqualTo(404);
    assertThat(head.headers().firstValue("X-Request-Id")).isPresent();

    assertThat(serverErrors()).isEqualTo(serverErrorsBefore);
  }

  /** Sem a cadeia de segurança, a chamada chega ao controller do caminho de erro, que dá 404. */
  @Test
  void controllerAnswersNotFoundWithoutTheContainerStatus() throws Exception {
    MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();

    for (String method : List.of("GET", "POST", "PUT", "DELETE")) {
      MockHttpServletResponse response =
          mvc.perform(MockMvcRequestBuilders.request(HttpMethod.valueOf(method), "/error"))
              .andReturn()
              .getResponse();

      assertThat(response.getStatus()).as(method).isEqualTo(404);
      assertThat(JSON.readTree(response.getContentAsString()).get("error").get("code").asString())
          .as(method)
          .isEqualTo("not_found");
    }
  }

  @Test
  void sendErrorBelowFourHundredIsNotFound() {
    for (int status : List.of(200, 302, 399)) {
      HttpResponse<String> response = send("GET", "/test/error-endpoint/send-error/" + status);

      assertThat(response.statusCode()).as("%d", status).isEqualTo(404);
      assertThat(JSON.readTree(response.body()).get("error").get("code").asString())
          .isEqualTo("not_found");
    }
  }

  @Test
  void serverErrorAndFilterExceptionStillAnswerInternalError() {
    HttpResponse<String> sendError = send("GET", "/test/error-endpoint/send-error/500");
    HttpResponse<String> filter = send("GET", FAILING_PATH);

    for (HttpResponse<String> response : List.of(sendError, filter)) {
      assertThat(response.statusCode()).isEqualTo(500);
      JsonNode body = JSON.readTree(response.body());
      assertThat(body.get("error").get("code").asString()).isEqualTo("internal_error");
      assertThat(body.get("request_id").asString())
          .isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
    }
    assertThat(filter.body()).doesNotContain("failure in a test filter");
  }

  private long serverErrors() {
    return meters.find("http.server.requests").timers().stream()
        .filter(timer -> "SERVER_ERROR".equals(timer.getId().getTag("outcome")))
        .mapToLong(Timer::count)
        .sum();
  }

  private HttpResponse<String> send(String method, String path) {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .method(method, HttpRequest.BodyPublishers.noBody())
            .build();
    try (HttpClient client = HttpClient.newHttpClient()) {
      return client.send(request, HttpResponse.BodyHandlers.ofString());
    } catch (IOException error) {
      throw new IllegalStateException("HTTP call failed", error);
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("HTTP call interrupted", error);
    }
  }
}
