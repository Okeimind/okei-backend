package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import io.github.okeimind.api.contract.OpenApiContract;
import io.github.okeimind.api.contract.TooManyRequestsContract;
import io.github.okeimind.api.contract.TooManyRequestsContract.Origin;
import io.github.okeimind.shared.PublicRouteClass;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.json.JsonMapper;

/**
 * O filtro das rotas públicas sobre as rotas reais do Spring MVC, com o balde local decidindo: cada
 * classe tem o seu valor por minuto e o seu balde por endereço, a requisição a mais recebe 429 com
 * {@code Retry-After} sem chegar ao controller, e o recurso estático, a rota isenta, a sem
 * declaração e a inexistente não consomem.
 */
class PublicRouteLimitFilterTest {

  private static final String CLIENT = "203.0.113.7";
  private static final OpenApiContract CONTRACT = OpenApiContract.load();

  private final TestLimiters limiters = new TestLimiters();
  private final AnnotationConfigWebApplicationContext context =
      new AnnotationConfigWebApplicationContext();
  private PublicRoutes routes;
  private MockMvc mvc;

  @BeforeEach
  void startTheRoutes() {
    context.setServletContext(new MockServletContext());
    context.register(Routes.class);
    context.refresh();
    AddressRateLimitProperties properties = AddressRateLimitPropertiesTest.bound(Map.of());
    PublicRouteRateLimiter limiter =
        new PublicRouteRateLimiter(
            properties.clientIpResolver(new SimpleMeterRegistry()),
            each ->
                new AddressLimiter(
                    limiters.keys,
                    BucketClass.of(each),
                    properties.policyOf(each),
                    limiters.limiters.of(BucketClass.of(each), properties.localMaxKeysOf(each)),
                    AddressAdmission.ANY,
                    limiters.prefixes(BucketClass.of(each), properties.policyOf(each))));
    routes =
        new PublicRoutes(() ->
            context.getBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class));
    mvc =
        MockMvcBuilders.webAppContextSetup(context)
            .addFilters(new PublicRouteLimitFilter(routes, limiter, JsonMapper.builder().build()))
            .build();
  }

  @AfterEach
  void close() {
    context.close();
    limiters.close();
  }

  @ParameterizedTest
  @CsvSource({
    "POST, /test/public/session, 30, 2",
    "POST, /test/public/sign, 30, 2",
    "GET, /test/public/validate/code-1, 20, 3",
    "POST, /test/public/validate, 5, 12"
  })
  void eachClassAllowsItsValuePerMinuteAndThenAnswers429(
      String method, String path, int perMinute, String retryAfter) throws Exception {
    for (int i = 0; i < perMinute; i++) {
      assertThat(call(method, path, CLIENT).getStatus()).as("request %d", i + 1).isEqualTo(200);
    }
    int calls = PublicRouteTestController.CALLS.get();

    MockHttpServletResponse refused = call(method, path, CLIENT);

    assertThat(refused.getStatus()).isEqualTo(429);
    assertThat(refused.getHeader("Retry-After")).isEqualTo(retryAfter);
    assertThat(refused.getContentAsString()).contains("rate_limited").doesNotContain(CLIENT);
    assertThat(refused.getHeaderNames()).noneMatch(name -> name.startsWith("X-RateLimit"));
    assertThat(
            TooManyRequestsContract.problems(
                CONTRACT, Origin.PUBLIC_ROUTE, refused.getHeaderNames()))
        .isEmpty();
    assertThat(PublicRouteTestController.CALLS.get()).isEqualTo(calls);
    // Outro endereço tem o seu balde.
    assertThat(call(method, path, "198.51.100.9").getStatus()).isEqualTo(200);
  }

  @Test
  void eachClassHasItsOwnBucket() throws Exception {
    for (int i = 0; i < 6; i++) {
      call("POST", PublicRouteTestController.BY_FILE, CLIENT);
    }
    assertThat(call("POST", PublicRouteTestController.BY_FILE, CLIENT).getStatus()).isEqualTo(429);

    assertThat(call("GET", PublicRouteTestController.BY_CODE, CLIENT).getStatus()).isEqualTo(200);
    assertThat(call("POST", PublicRouteTestController.SIGN, CLIENT).getStatus()).isEqualTo(200);
    assertThat(call("POST", PublicRouteTestController.TOKEN, CLIENT).getStatus()).isEqualTo(200);

    // Assinar e a troca do token têm o mesmo valor por minuto, e mesmo assim baldes diferentes.
    for (int i = 0; i < 30; i++) {
      call("POST", PublicRouteTestController.SIGN, CLIENT);
    }
    assertThat(call("POST", PublicRouteTestController.SIGN, CLIENT).getStatus()).isEqualTo(429);
    assertThat(call("POST", PublicRouteTestController.TOKEN, CLIENT).getStatus()).isEqualTo(200);
  }

  /** O rótulo separa as classes na métrica e o destino da chave nova com o mapa local no teto. */
  @ParameterizedTest
  @CsvSource({
    "POST, /test/public/session, public_token_otp",
    "POST, /test/public/sign, public_sign",
    "GET, /test/public/validate/code-1, public_validator_code",
    "POST, /test/public/validate, public_validator_file"
  })
  void eachRouteCountsOnTheLabelOfItsClass(String method, String path, String label)
      throws Exception {
    call(method, path, CLIENT);

    assertThat(limiters.registry.getMeters())
        .singleElement()
        .satisfies(meter -> assertThat(meter.getId().getTag("bucket")).isEqualTo(label));
  }

  /** O arquivo enviado conta na mesma rota, e o caminho com variável é uma rota só. */
  @Test
  void multipartAndPathVariableShareTheBucketOfTheRoute() throws Exception {
    for (int i = 0; i < 5; i++) {
      assertThat(upload().getStatus()).isEqualTo(200);
    }
    assertThat(upload().getStatus()).isEqualTo(429);

    for (int i = 0; i < 20; i++) {
      call("GET", "/test/public/validate/code-" + i, CLIENT);
    }
    assertThat(call("GET", "/test/public/validate/code-99", CLIENT).getStatus()).isEqualTo(429);
  }

  @ParameterizedTest
  @CsvSource({
    "GET, /test/public/asset.txt, 200",
    "GET, /test/public/exempt, 200",
    "GET, /test/public/undeclared, 200",
    "GET, /test/public/missing, 404",
    "DELETE, /test/public/sign, 405"
  })
  void nothingButALimitedRouteConsumes(String method, String path, int status) throws Exception {
    for (int i = 0; i < 100; i++) {
      assertThat(call(method, path, CLIENT).getStatus()).isEqualTo(status);
    }
    assertThat(limiters.registry.getMeters()).isEmpty();
  }

  /** A procura antecipada da rota não deixa rastro na requisição que segue para o despacho. */
  @Test
  void lookingUpTheRouteLeavesNoAttributeOnTheRequest() {
    MockHttpServletRequest request =
        new MockHttpServletRequest("GET", PublicRouteTestController.BY_CODE);
    List<String> before = Collections.list(request.getAttributeNames());

    assertThat(routes.classOf(request)).isEqualTo(PublicRouteClass.VALIDATE_BY_CODE);

    assertThat(Collections.list(request.getAttributeNames())).isEqualTo(before);
  }

  @Test
  void unreadablePathHasNoClass() {
    assertThat(routes.classOf(new MockHttpServletRequest("GET", "/test/public/validate/%zz")))
        .isNull();
  }

  private MockHttpServletResponse call(String method, String path, String address)
      throws Exception {
    return perform(method.equals("GET") ? get(path) : request(method, path), address);
  }

  private static AbstractMockHttpServletRequestBuilder<?> request(String method, String path) {
    return method.equals("POST") ? post(path) : delete(path);
  }

  private MockHttpServletResponse upload() throws Exception {
    return perform(
        multipart(PublicRouteTestController.BY_FILE).file("file", new byte[] {1, 2, 3}), CLIENT);
  }

  private MockHttpServletResponse perform(
      AbstractMockHttpServletRequestBuilder<?> request, String address) throws Exception {
    return mvc.perform(
            request.with(built -> {
              built.setRemoteAddr(address);
              return built;
            }))
        .andReturn()
        .getResponse();
  }

  @TestConfiguration(proxyBeanMethods = false)
  @EnableWebMvc
  static class Routes implements WebMvcConfigurer {

    @Bean
    PublicRouteTestController publicRouteTestController() {
      return new PublicRouteTestController();
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
      registry.addResourceHandler("/**").addResourceLocations("classpath:/static/");
    }
  }
}
