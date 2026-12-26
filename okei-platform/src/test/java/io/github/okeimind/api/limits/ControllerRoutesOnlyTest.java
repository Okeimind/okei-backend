package io.github.okeimind.api.limits;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import archfixtures.functionalroute.FunctionalRoutes;
import archfixtures.functionalroute.LambdaHandler;
import archfixtures.functionalroute.OtherFunctionalRoutes;
import archfixtures.functionalroute.OwnHttpRequestHandler;
import io.github.okeimind.OkeiApplication;
import io.github.okeimind.api.ApiRole;
import io.github.okeimind.shared.TestEnvironments;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.web.HttpRequestHandler;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.function.support.RouterFunctionMapping;
import org.springframework.web.servlet.handler.AbstractUrlHandlerMapping;
import org.springframework.web.servlet.handler.SimpleUrlHandlerMapping;

/**
 * Na subida do papel {@code api}, só o mapeamento dos controllers atende a {@code /v1}: a rota
 * funcional, em qualquer caminho, e o tratador ligado pelo nome do bean impedem a subida.
 */
class ControllerRoutesOnlyTest {

  /**
   * O contexto de hoje sobe, com os mapeamentos do Spring no lugar e nenhum deles na {@code /v1}.
   */
  @Test
  void theApiRoleStartsWithTheMappingsOfTheFramework() {
    try (ConfigurableApplicationContext context = start()) {
      Map<String, HandlerMapping> mappings = ControllerRoutesOnly.mappings(context);

      assertThat(mappings).containsKeys("requestMappingHandlerMapping", "routerFunctionMapping");
      assertThat(mappings.get("routerFunctionMapping"))
          .isInstanceOfSatisfying(
              RouterFunctionMapping.class,
              functional -> assertThat(functional.getRouterFunction()).isNull());
      assertThat(ControllerRoutesOnly.refused(mappings)).isEmpty();
      assertThat(
              mappings.values().stream()
                  .filter(AbstractUrlHandlerMapping.class::isInstance)
                  .map(AbstractUrlHandlerMapping.class::cast)
                  .flatMap(urls -> urls.getHandlerMap().keySet().stream()))
          .noneMatch(path -> path.startsWith("/v1") || path.startsWith("/*"));
    }
  }

  @Test
  void functionalRouteStopsTheStartWithoutItsPath() {
    assertRefused("routerFunctionMapping", FunctionalRoutes.class);
    assertRefused("routerFunctionMapping", OtherFunctionalRoutes.class);
  }

  @Test
  void handlerBoundByTheNameOfTheBeanStopsTheStart() {
    assertRefused("beanNameHandlerMapping", OwnHttpRequestHandler.class);
    assertRefused("beanNameHandlerMapping", LambdaHandler.class);
  }

  /** O que decide é o primeiro segmento do caminho, e o mapeamento desconhecido não passa. */
  @Test
  void onlyAMappingAwayFromTheApiPasses() {
    assertThat(refusedWith("/v1/files/**")).containsExactly("probe");
    assertThat(refusedWith("/v1")).containsExactly("probe");
    assertThat(refusedWith("/**")).containsExactly("probe");
    assertThat(refusedWith("/{area}/x")).containsExactly("probe");
    assertThat(refusedWith("/v?/x")).containsExactly("probe");
    assertThat(refusedWith("/assets/**")).isEmpty();
    assertThat(refusedWith("/v10/x")).isEmpty();
    assertThat(refusedWith("/")).isEmpty();
    assertThat(ControllerRoutesOnly.refused(Map.of("unknown", request -> null)))
        .containsExactly("unknown");

    SimpleUrlHandlerMapping fallback = new SimpleUrlHandlerMapping();
    fallback.setDefaultHandler(new Object());
    assertThat(ControllerRoutesOnly.refused(Map.of("fallback", fallback)))
        .containsExactly("fallback");
  }

  private static List<String> refusedWith(String path) {
    HttpRequestHandler handler = (request, response) -> {};
    SimpleUrlHandlerMapping mapping = new SimpleUrlHandlerMapping(Map.of(path, handler));
    mapping.setApplicationContext(new StaticApplicationContext());
    return ControllerRoutesOnly.refused(Map.of("probe", mapping));
  }

  private static void assertRefused(String mapping, Class<?> bait) {
    assertThatThrownBy(() -> start(bait).close())
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            "Refusing to start: only controllers serve the /v1, and these handler mappings may"
                + " reach it: "
                + mapping);
  }

  private static ConfigurableApplicationContext start(Class<?>... extra) {
    Class<?>[] sources = Arrays.copyOf(extra, extra.length + 1);
    sources[extra.length] = OkeiApplication.class;
    return new SpringApplicationBuilder(sources)
        .properties(
            TestEnvironments.OUTSIDE_LOCAL_MODE, "server.port=0", TestEnvironments.LOOPBACK_ONLY)
        .initializers(new ApiRole.Initializer())
        .profiles("api")
        .run();
  }
}
