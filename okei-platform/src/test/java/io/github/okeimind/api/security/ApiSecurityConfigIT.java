package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static io.github.okeimind.api.security.ApiHttp.bodyWithoutRequestId;
import static io.github.okeimind.api.security.ApiHttp.json;
import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.FilterRegistration;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * Configuração do Spring Security no contexto real: sem usuário em memória nem senha gerada, filtro
 * de chave uma vez por requisição e fora do contêiner, sem sessão, cookie ou CSRF, mecanismos não
 * usados desligados, 404 fora de {@code /v1/**} e da lista fixa, 400 do firewall, e 401 e 403 no
 * modelo de erro, nunca 500.
 *
 * <p>O contexto é próprio desta classe (propriedade só dela), para o log da subida cair na captura.
 */
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = "okei.test.context=api-security-config")
class ApiSecurityConfigIT extends ApiTestBase {

  @Autowired ServletWebServerApplicationContext context;

  // Beans e subida

  @Test
  void noUserStoreNoPasswordEncoderAndNoGeneratedPassword(CapturedOutput output) {
    assertThat(context.getBeanNamesForType(UserDetailsService.class)).isEmpty();
    assertThat(context.getBeanNamesForType(PasswordEncoder.class)).isEmpty();
    assertThat(context.getBeanNamesForType(AuthenticationProvider.class)).isEmpty();
    assertThat(context.getBeanNamesForType(AuthenticationManager.class)).isEmpty();
    assertThat(output.getAll()).containsIgnoringCase("Started ");
    assertThat(output.getAll())
        .doesNotContainIgnoringCase("generated security password")
        .doesNotContainIgnoringCase("security password");
  }

  @Test
  void keyFilterRunsOncePerRequestAndIsNotAContainerFilter() {
    List<String> containerFilters = new ArrayList<>();
    for (FilterRegistration registration :
        context.getServletContext().getFilterRegistrations().values()) {
      containerFilters.add(registration.getClassName());
    }
    assertThat(containerFilters).noneMatch(name -> name.contains("ApiKeyAuthenticationFilter"));

    int before = counting().calls();
    http.get("/v1/test/baits", bearer(f.x1Key));
    http.get("/v1/test/baits", null);
    http.post("/v1/test/baits", bearer(f.x1Key), "{\"label\": \"x1-once\"}");
    http.get("/v1/does-not-exist", bearer(f.x1Key));
    assertThat(counting().calls() - before).isEqualTo(4);

    http.get("/actuator/health", bearer(f.x1Key));
    http.get("/elsewhere", bearer(f.x1Key));
    assertThat(counting().calls() - before).isEqualTo(4);
  }

  @Test
  void requestIdComesBeforeTheSecurityChain() {
    String sent = UUID.randomUUID().toString();
    HttpResponse<String> unauthorized =
        http.send("GET", "/v1/test/baits", Map.of("X-Request-Id", sent), null);
    HttpResponse<String> forbidden = http.get("/v1/test/baits", bearer(f.xOffKey));

    assertThat(unauthorized.headers().firstValue("X-Request-Id")).contains(sent);
    assertThat(json(unauthorized).get("request_id").asString()).isEqualTo(sent);
    assertThat(json(forbidden).get("request_id").asString())
        .isEqualTo(forbidden.headers().firstValue("X-Request-Id").orElseThrow());
  }

  // Sessão, cookie, CSRF e mecanismos desligados

  @Test
  void noResponseCreatesASessionOrSetsACookie() {
    List<HttpResponse<String>> responses =
        List.of(
            http.get("/v1/test/baits", bearer(f.x1Key)),
            http.post("/v1/test/baits", bearer(f.x1Key), "{\"label\": \"x1-cookie\"}"),
            http.get("/v1/test/baits", null),
            http.get("/v1/test/webhooks", bearer(f.x1Key)),
            http.get("/v1/test/baits", bearer(f.xOffKey)),
            http.get("/v1/test/baits/x2", bearer(f.x1Key)),
            http.get("/login", null),
            http.get("/actuator/health", null),
            http.send("GET", "/v1/test/baits", Map.of("Cookie", "JSESSIONID=forged"), null));
    for (HttpResponse<String> response : responses) {
      assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
    }
  }

  @Test
  void postWithAValidKeyAndWithoutCsrfTokenIsNotRefusedByCsrf() {
    HttpResponse<String> response =
        http.post("/v1/test/baits", bearer(f.x1Key), "{\"label\": \"x1-no-csrf\"}");

    assertThat(response.statusCode()).isEqualTo(201);
  }

  @Test
  void basicHeaderGetsTheInvalidCredentialResponse() {
    String basic =
        "Basic "
            + java.util.Base64.getEncoder()
                .encodeToString(
                    ("user:" + f.x1Key.key()).getBytes(java.nio.charset.StandardCharsets.UTF_8));

    HttpResponse<String> response = http.get("/v1/test/baits", basic);
    HttpResponse<String> reference = http.get("/v1/test/baits", null);

    assertThat(response.statusCode()).isEqualTo(401);
    assertThat(bodyWithoutRequestId(response)).isEqualTo(bodyWithoutRequestId(reference));
    assertThat(response.headers().allValues("WWW-Authenticate")).containsExactly("Bearer");
  }

  @Test
  void loginAndLogoutDoNotExist() {
    for (String method : List.of("GET", "POST")) {
      for (String path : List.of("/login", "/logout", "/v1/login", "/v1/logout")) {
        HttpResponse<String> response =
            http.send(method, path, Map.of("Authorization", bearer(f.x1Key)), "");
        assertThat(response.statusCode()).as(method + " " + path).isEqualTo(404);
        assertThat(json(response).get("error").get("code").asString()).isEqualTo("not_found");
      }
    }
  }

  // Rotas fora da API

  @Test
  void routeOutsideTheApiAndTheFixedListIsNotFoundInTheErrorModel() {
    for (String path :
        List.of(
            "/",
            "/index.html",
            "/error",
            "/actuator",
            "/actuator/env",
            "/actuator/info",
            "/api/v1/test/baits",
            "/V1/test/baits",
            "/s/anything",
            "/test/kernel/ok")) {
      for (String authorization : new String[] {null, bearer(f.x1Key)}) {
        HttpResponse<String> response = http.get(path, authorization);
        assertThat(response.statusCode()).as(path).isEqualTo(404);
        JsonNode body = json(response);
        assertThat(body.get("error").get("code").asString()).as(path).isEqualTo("not_found");
        assertThat(body.get("request_id").asString())
            .isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
      }
    }
    assertThat(http.get("/actuator/health", null).statusCode()).isEqualTo(200);
    assertThat(http.send("POST", "/actuator/health", Map.of(), "").statusCode()).isEqualTo(404);
  }

  @Test
  void requestRefusedByTheFirewallIsABadRequestInTheErrorModel() {
    for (String target :
        List.of(
            "/v1/test/baits;jsessionid=x",
            "/v1/test;x/baits",
            "/v1/test%2Fbaits",
            "/v1/test%2fbaits",
            "/v1/test%5Cbaits",
            "/v1/../v1/test/baits",
            "/v1/test/../test/baits",
            "/v1/test/%2e%2e/test/baits",
            "/v1/test//baits",
            "/elsewhere;x")) {
      for (String authorization : new String[] {null, "Authorization: " + bearer(f.x1Key)}) {
        String response =
            authorization == null
                ? http.raw("GET", target)
                : http.raw("GET", target, authorization);
        assertThat(response).as(target).startsWith("HTTP/1.1 400 ");
        String body = response.substring(response.indexOf("\r\n\r\n") + 4);
        assertThat(body).as(target + " " + response).startsWith("{");
        assertThat(json(body).get("error").get("code").asString())
            .as(target)
            .isEqualTo("bad_request");
        assertThat(json(body).get("request_id").asString()).as(target).isNotBlank();
      }
    }
  }

  // 401 e 403 no modelo de erro, nunca 500

  @Test
  void securityExceptionsThatReachTheControllerAreUnauthorizedAndForbidden(CapturedOutput output) {
    int linesBefore = output.getAll().length();

    HttpResponse<String> authentication =
        http.get("/v1/test/authentication-failure", bearer(f.x1Key));
    HttpResponse<String> denied = http.get("/v1/test/access-denied", bearer(f.x1Key));
    HttpResponse<String> missingScope = http.get("/v1/test/webhooks", bearer(f.x1Key));

    assertThat(authentication.statusCode()).isEqualTo(401);
    assertThat(authentication.headers().allValues("WWW-Authenticate")).containsExactly("Bearer");
    assertThat(json(authentication).get("error").get("code").asString()).isEqualTo("unauthorized");
    for (HttpResponse<String> response : List.of(denied, missingScope)) {
      assertThat(response.statusCode()).isEqualTo(403);
      assertThat(json(response).get("error").get("code").asString()).isEqualTo("forbidden");
      assertThat(response.headers().allValues("WWW-Authenticate")).isEmpty();
    }
    assertThat(bodyWithoutRequestId(missingScope)).isEqualTo(bodyWithoutRequestId(denied));
    assertThat(bodyWithoutRequestId(authentication))
        .isEqualTo(bodyWithoutRequestId(http.get("/v1/test/baits", null)));
    String logged = output.getAll().substring(linesBefore);
    assertThat(logged).doesNotContain("\"level\":\"ERROR\"").doesNotContain("\"level\":\"WARN\"");
  }
}
