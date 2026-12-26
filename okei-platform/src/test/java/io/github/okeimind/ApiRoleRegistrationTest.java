package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.HmacKeys;
import io.github.okeimind.api.limits.RequestBodyLimitConfiguration;
import io.github.okeimind.api.paging.PagingConfiguration;
import io.github.okeimind.api.paging.PagingTestConfiguration;
import io.github.okeimind.api.paging.TestCursorKeys;
import io.github.okeimind.api.ratelimit.AuthFailureLimiter;
import io.github.okeimind.api.ratelimit.CredentialRateLimiter;
import io.github.okeimind.api.ratelimit.RateLimitConfiguration;
import io.github.okeimind.api.security.TargetAccountConfiguration;
import io.github.okeimind.privacy.InMemoryKms;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.adapters.worm.CompliantWormConfiguration;
import io.github.okeimind.shared.outbound.TestOutbound;
import jakarta.servlet.Filter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A {@code /v1} só existe no papel {@code api}. A aplicação sobe em cada papel fora do modo local,
 * com a configuração que o papel já exige (keystore e KMS no {@code api}, no {@code worker} e no
 * {@code seal}; TSA no {@code worker} e no {@code seal}), com a listagem de teste e um autenticador
 * de teste que aceita a credencial. No {@code api}, a cadeia da {@code /v1/**} tem o filtro de
 * chave, e a conta-alvo, a paginação, o limitador, o teto de corpo e as rotas da {@code /v1}
 * existem. Em {@code worker}, {@code seal} e {@code validator}, nada disso existe, a subida não
 * pede chave de HMAC, e a listagem e outra rota autenticada respondem 404 no modelo de erro, nunca
 * 500, mesmo com a credencial aceita; um {@code POST /v1/...} acima de 256 KiB também responde 404,
 * sem o 413 do teto de corpo.
 */
class ApiRoleRegistrationTest {

  /** Nome do filtro de chave, que é interno ao pacote da segurança da API. */
  private static final String API_KEY_FILTER = "ApiKeyAuthenticationFilter";

  private static final String LISTING = "/v1/test/paging/items?limit=5";
  private static final String OTHER_ROUTE = "/v1/test/paging/others";

  @Nested
  @ActiveProfiles("api")
  @Import(InMemoryKms.class)
  class Api extends RoleContext {
    Api() {
      super("api");
    }

    @DynamicPropertySource
    static void keystoreAndKeys(DynamicPropertyRegistry registry) {
      ProfilesHealthTest.registerKeystore(registry);
      ProfilesHealthTest.registerPdfGate(registry);
      registry.add(HmacKeys.CURSOR_KEY, TestCursorKeys::generated);
      registry.add(HmacKeys.BUCKET_KEY, TestCursorKeys::generated);
    }
  }

  /**
   * Fora do modo local, o worker só sobe com uma {@code WormPort} em modo compliance e com os beans
   * da âncora e das lápides, que precisam do banco principal.
   */
  @Nested
  @ActiveProfiles("worker")
  @Import({InMemoryKms.class, CompliantWormConfiguration.class, TestOutbound.FixedLookup.class})
  class Worker extends RoleContext {
    Worker() {
      super("worker");
    }

    @DynamicPropertySource
    static void tsaAndKeystore(DynamicPropertyRegistry registry) {
      ProfilesHealthTest.registerTsa(registry);
      ProfilesHealthTest.registerKeystore(registry);
      registry.add("okei.worm.minimum-retention", () -> "P3650D");
      ProfilesHealthTest.registerUnusedDatabase(registry);
    }
  }

  @Nested
  @ActiveProfiles("seal")
  @Import({InMemoryKms.class, TestOutbound.FixedLookup.class})
  class Seal extends RoleContext {
    Seal() {
      super("seal");
    }

    @DynamicPropertySource
    static void tsaAndKeystore(DynamicPropertyRegistry registry) {
      ProfilesHealthTest.registerTsa(registry);
      ProfilesHealthTest.registerKeystore(registry);
      ProfilesHealthTest.registerPdfGate(registry);
    }
  }

  @Nested
  @ActiveProfiles("validator")
  class Validator extends RoleContext {
    Validator() {
      super("validator");
    }

    @DynamicPropertySource
    static void pdfGate(DynamicPropertyRegistry registry) {
      ProfilesHealthTest.registerPdfGate(registry);
    }
  }

  @SpringBootTest(
      webEnvironment = WebEnvironment.RANDOM_PORT,
      properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, "server.address=127.0.0.1"})
  @Import(PagingTestConfiguration.class)
  abstract static class RoleContext {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final String role;

    @LocalServerPort private int port;

    @Autowired private ApplicationContext context;

    @Autowired private Environment environment;

    @Autowired private FilterChainProxy security;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping mapping;

    RoleContext(String role) {
      this.role = role;
    }

    private boolean api() {
      return role.equals("api");
    }

    @Test
    void startsInTheRole() {
      assertThat(environment.getActiveProfiles()).containsExactly(role);
    }

    @Test
    void v1ChainHasTheKeyFilterOnlyInTheApiRole() {
      SecurityFilterChain chain = chainFor("/v1/test/paging/items");
      List<String> filters =
          chain.getFilters().stream().map(filter -> filter.getClass().getSimpleName()).toList();
      List<String> everyFilter =
          security.getFilterChains().stream()
              .flatMap(each -> each.getFilters().stream())
              .map(Filter::getClass)
              .map(Class::getSimpleName)
              .toList();

      if (api()) {
        assertThat(filters).contains(API_KEY_FILTER);
        assertThat(filters.indexOf(API_KEY_FILTER))
            .isLessThan(filters.indexOf("AuthorizationFilter"));
      } else {
        assertThat(everyFilter).doesNotContain(API_KEY_FILTER);
      }
    }

    @Test
    void beansThatOnlyServeTheV1ExistOnlyInTheApiRole() {
      Map<Class<?>, Integer> found =
          Map.of(
              TargetAccountConfiguration.class,
              count(TargetAccountConfiguration.class),
              PagingConfiguration.class,
              count(PagingConfiguration.class),
              RateLimitConfiguration.class,
              count(RateLimitConfiguration.class),
              CredentialRateLimiter.class,
              count(CredentialRateLimiter.class),
              AuthFailureLimiter.class,
              count(AuthFailureLimiter.class),
              RequestBodyLimitConfiguration.class,
              count(RequestBodyLimitConfiguration.class));

      assertThat(context.containsBean("publicRouteLimitFilter")).as(role).isEqualTo(api());
      found.forEach((type, beans) ->
          assertThat(beans).as(role + " " + type.getSimpleName()).isEqualTo(api() ? 1 : 0));
    }

    /** O limite das rotas públicas roda depois do teto de corpo e antes da cadeia de segurança. */
    @Test
    void publicRouteLimitRunsBetweenTheBodyLimitAndTheSecurityChain() {
      if (api()) {
        FilterRegistrationBean<?> filter =
            context.getBean("publicRouteLimitFilter", FilterRegistrationBean.class);
        assertThat(filter.getOrder())
            .isGreaterThan(RequestBodyLimitConfiguration.ORDER)
            .isLessThan(SecurityFilterProperties.DEFAULT_FILTER_ORDER);
      }
    }

    @Test
    void routesUnderTheV1ExistOnlyInTheApiRole() {
      List<String> v1 =
          mapping.getHandlerMethods().keySet().stream()
              .flatMap(info -> info.getPatternValues().stream())
              .filter(path -> path.startsWith("/v1"))
              .toList();

      if (api()) {
        assertThat(v1).contains("/v1/test/paging/items", "/v1/test/paging/others");
      } else {
        assertThat(v1).isEmpty();
      }
    }

    @Test
    void rolesWithoutTheV1HaveNoHmacKeyConfigured() {
      if (!api()) {
        for (String property : HmacKeys.PROPERTIES) {
          assertThat(environment.containsProperty(property)).as(property).isFalse();
        }
      }
    }

    @Test
    void listingAndAuthenticatedRouteAnswerOnlyInTheApiRole() throws Exception {
      String credential = PagingTestConfiguration.accountAuthorization();
      for (String path : List.of(LISTING, OTHER_ROUTE)) {
        HttpResponse<String> accepted = get(path, credential);
        HttpResponse<String> anonymous = get(path, null);

        if (api()) {
          assertThat(accepted.statusCode()).as(path).isEqualTo(200);
          assertThat(anonymous.statusCode()).as(path).isEqualTo(401);
        } else {
          assertNotFound(path, accepted);
          assertNotFound(path, anonymous);
        }
      }
    }

    /** Corpo acima do teto: 413 no {@code api}, pelo filtro; 404 nos outros, pela cadeia padrão. */
    @Test
    void largeBodyUnderTheV1MeetsTheBodyLimitOnlyInTheApiRole() throws Exception {
      String body = "{\"x\": \"" + "a".repeat(300 * 1024) + "\"}";
      HttpRequest request =
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/test/paging/items"))
              .timeout(Duration.ofSeconds(20))
              .header("Content-Type", "application/json")
              .header("Authorization", PagingTestConfiguration.accountAuthorization())
              .POST(HttpRequest.BodyPublishers.ofString(body))
              .build();
      HttpResponse<String> response;
      try (HttpClient client = HttpClient.newHttpClient()) {
        response = client.send(request, HttpResponse.BodyHandlers.ofString());
      }

      if (api()) {
        assertThat(response.statusCode()).isEqualTo(413);
      } else {
        assertNotFound("POST /v1/test/paging/items", response);
      }
    }

    private void assertNotFound(String path, HttpResponse<String> response) {
      assertThat(response.statusCode()).as(path).isEqualTo(404);
      assertThat(response.headers().firstValue("Content-Type"))
          .hasValueSatisfying(type -> assertThat(type).startsWith("application/json"));
      JsonNode error = JSON.readTree(response.body()).path("error");
      assertThat(error.path("code").asString()).as(path).isEqualTo("not_found");
      assertThat(JSON.readTree(response.body()).path("request_id").asString()).isNotBlank();
      assertThat(response.headers().map().keySet())
          .noneMatch(name -> name.toLowerCase().startsWith("x-ratelimit"));
    }

    private int count(Class<?> type) {
      return context.getBeanNamesForType(type).length;
    }

    private SecurityFilterChain chainFor(String path) {
      MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
      request.setServletPath(path);
      return security.getFilterChains().stream()
          .filter(chain -> chain.matches(request))
          .findFirst()
          .orElseThrow();
    }

    private HttpResponse<String> get(String path, @Nullable String authorization) throws Exception {
      HttpRequest.Builder request =
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
              .timeout(Duration.ofSeconds(20))
              .GET();
      if (authorization != null) {
        request.header("Authorization", authorization);
      }
      try (HttpClient client = HttpClient.newHttpClient()) {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
      }
    }
  }
}
