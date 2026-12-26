package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import archfixtures.registeredbody.api.BinaryBodyController;
import archfixtures.registeredbody.api.BodyDtoController;
import archfixtures.registeredbody.api.BodyServletController;
import archfixtures.registeredbody.api.BodyStreamController;
import archfixtures.registeredbody.api.InheritedReadController;
import archfixtures.registeredbody.api.NestedTypesController;
import archfixtures.unseenbody.api.PreloadedStreamController;
import archfixtures.unseenbody.api.PreloadingAdvice;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import io.github.okeimind.api.ApiRole;
import io.github.okeimind.api.limits.BinaryUpload;
import io.github.okeimind.api.limits.BinaryUploadRoutes;
import io.github.okeimind.api.limits.BinaryUploads;
import io.github.okeimind.api.limits.RequestBodyLimitFilter;
import io.github.okeimind.shared.TestEnvironments;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.NestedTestConfiguration;
import org.springframework.test.context.NestedTestConfiguration.EnclosingConfiguration;
import org.springframework.util.unit.DataSize;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.RequestMappingInfoHandlerMapping;

/**
 * Segunda barreira da regra do corpo: aplica as conferências do {@link ValidRequestBodyRuleTest} às
 * rotas que o Spring MVC registrou sob a {@code /v1} no papel {@code api}, e confere a lista de
 * operações binárias contra elas nos dois sentidos. O contexto tem os controllers de produção e um
 * de controle; os de apoio de outros testes ficam fora, porque alguns recebem corpo fora da regra
 * de propósito.
 */
@SpringBootTest(properties = TestEnvironments.OUTSIDE_LOCAL_MODE)
@ApiRole
@Import(BodyDtoController.class)
class RequestBodyRoutesTest {

  private static final String DTO_ROUTE = "POST /v1/test/qa-body/dto";
  private static final String BINARY_PATH = "/v1/test/binary/{id}/content";
  private static final List<String> PDF = List.of("application/pdf");
  private static final DataSize LIMIT = DataSize.ofMegabytes(1);
  private static final BinaryUpload LISTED = new BinaryUpload("POST", BINARY_PATH, LIMIT, PDF);

  @Autowired private ApplicationContext context;
  @Autowired private BinaryUploads uploads;
  @Autowired private FilterRegistrationBean<RequestBodyLimitFilter> filter;

  /** Rotas sob {@code /v1}, como {@code POST /v1/x}, com o método que atende cada uma. */
  private static Map<String, HandlerMethod> v1Handlers(ApplicationContext context) {
    Map<String, HandlerMethod> handlers = new TreeMap<>();
    for (RequestMappingInfoHandlerMapping mapping : mappings(context)) {
      for (Map.Entry<RequestMappingInfo, HandlerMethod> entry :
          mapping.getHandlerMethods().entrySet()) {
        for (String route : BinaryUploadRoutes.routesOf(entry.getKey())) {
          if (ControllerMappings.isUnderV1(route.substring(route.indexOf(' ') + 1))) {
            handlers.put(route, entry.getValue());
          }
        }
      }
    }
    return handlers;
  }

  private static Collection<RequestMappingInfoHandlerMapping> mappings(ApplicationContext context) {
    return context.getBeansOfType(RequestMappingInfoHandlerMapping.class).values();
  }

  /** Violações das rotas registradas, com a rota no começo do texto. */
  private static List<String> violations(ApplicationContext context, BinaryUploads uploads) {
    List<String> found = new ArrayList<>();
    v1Handlers(context)
        .forEach((route, handler) -> {
          Method method = handler.getMethod();
          for (Parameter parameter : method.getParameters()) {
            ValidRequestBodyRuleTest.problem(parameter, true, true, uploads.contains(route))
                .ifPresent(text ->
                    found.add(route + ": " + method.getName() + " reads parameter " + text));
          }
          ValidRequestBodyRuleTest.modelMethodProblems(handler.getBeanType())
              .forEach(text -> found.add(route + ": " + text));
          new ClassFileImporter()
              .importClasses(classesOf(handler.getBeanType())).stream()
                  .flatMap(type -> ValidRequestBodyRuleTest.bodyReads(type).stream())
                  .distinct()
                  .forEach(text -> found.add(route + ": " + text));
        });
    context
        .getBeansWithAnnotation(ControllerAdvice.class)
        .values()
        .forEach(advice ->
            found.addAll(
                ValidRequestBodyRuleTest.modelMethodProblems(AopUtils.getTargetClass(advice))));
    return found;
  }

  /**
   * A classe do método registrado, as superclasses dela e as classes declaradas dentro delas. As do
   * JDK ficam de fora, e cada classe entra uma vez: um enum aninhado leva a {@code Enum}, e uma
   * classe aninhada pode estender a que a contém.
   */
  private static Set<Class<?>> classesOf(Class<?> controller) {
    Set<Class<?>> classes = new LinkedHashSet<>();
    Deque<Class<?>> pending = new ArrayDeque<>(List.of(controller));
    while (!pending.isEmpty()) {
      Class<?> type = pending.pop();
      if (type.getName().startsWith("java.") || !classes.add(type)) {
        continue;
      }
      if (type.getSuperclass() != null) {
        pending.push(type.getSuperclass());
      }
      pending.addAll(List.of(type.getDeclaredClasses()));
    }
    return classes;
  }

  @Test
  void registeredRoutesTakeTheBodyOnlyAsADto() {
    assertThat(v1Handlers(context)).isNotEmpty().containsKey(DTO_ROUTE);

    assertThat(violations(context, uploads)).isEmpty();
  }

  /** A lista de produção é vazia, e nenhuma rota de produção recebe corpo binário. */
  @Test
  void productionListIsEmptyAndMatchesTheRegisteredRoutes() {
    assertThat(uploads.operations()).isEmpty();
    assertThat(RequestBodyLimitFilter.BINARY_UPLOADS).isEmpty();
    assertThat(mappings(context)).isNotEmpty();
    assertThat(BinaryUploadRoutes.binaryRoutes(mappings(context))).isEmpty();
    assertThat(BinaryUploadRoutes.conflicts(uploads, mappings(context))).isEmpty();
  }

  @Test
  void filterReadsTheListOfTheContext() {
    assertThat(filter.getFilter().binaryUploads()).isSameAs(uploads);
  }

  /** Corpo fora da regra, registrado como rota. */
  @Nested
  @NestedTestConfiguration(EnclosingConfiguration.OVERRIDE)
  @SpringBootTest(properties = TestEnvironments.OUTSIDE_LOCAL_MODE)
  @ApiRole
  @Import({
    BodyStreamController.class,
    BodyServletController.class,
    NestedTypesController.class,
    InheritedReadController.class,
    PreloadedStreamController.class,
    PreloadingAdvice.class,
    BodyDtoController.class
  })
  class RegisteredBaits {

    @Autowired private ApplicationContext baits;

    @Test
    void everyBaitRouteIsRejectedAndTheDtoPasses() {
      String route = "POST /v1/test/qa-body/";

      assertThat(v1Handlers(baits)).containsKey(DTO_ROUTE);
      assertThat(violations(baits, new BinaryUploads(List.of())))
          .containsExactlyInAnyOrder(
              route
                  + "input-stream: inputStream reads parameter 0 as InputStream, which reads the"
                  + " body by hand",
              route + "reader: reader reads parameter 0 as Reader, which reads the body by hand",
              route
                  + "implicit: implicit reads parameter 0 of type Filter without a binding"
                  + " annotation, an implicit @ModelAttribute",
              route
                  + "servlet: archfixtures.registeredbody.api.BodyServletController.servlet("
                  + "jakarta.servlet.http.HttpServletRequest) reads the body with getInputStream"
                  + " of the request",
              route
                  + "nested-types: archfixtures.registeredbody.api.NestedTypesController$Narrow.read("
                  + "jakarta.servlet.http.HttpServletRequest) reads the body with getInputStream"
                  + " of the request",
              "POST /v1/test/unseen/preloaded-stream:"
                  + " archfixtures.unseenbody.api.PreloadedStreamController.load runs before the"
                  + " handler and reads parameter 0 as InputStream, which reads the body by hand",
              "archfixtures.unseenbody.api.PreloadingAdvice.loadReader runs before the handler and"
                  + " reads parameter 0 as Reader, which reads the body by hand",
              "archfixtures.unseenbody.api.PreloadingAdvice.loadEntity runs before the handler and"
                  + " reads parameter 0 as HttpEntity, which the Spring MVC does not validate; use"
                  + " @Valid @RequestBody",
              route
                  + "inherited: archfixtures.registeredbody.support.BodyReadingBase.firstByte("
                  + "jakarta.servlet.http.HttpServletRequest) reads the body with getInputStream"
                  + " of the request");
    }
  }

  /** Lista de teste com a rota binária registrada, e cada desvio possível entre as duas. */
  @Nested
  @NestedTestConfiguration(EnclosingConfiguration.OVERRIDE)
  @SpringBootTest(properties = TestEnvironments.OUTSIDE_LOCAL_MODE)
  @ApiRole
  @Import({BinaryBodyController.class, BodyDtoController.class, ListedUpload.class})
  class RegisteredBinaryUpload {

    @Autowired private ApplicationContext baits;
    @Autowired private BinaryUploads listed;
    @Autowired private FilterRegistrationBean<RequestBodyLimitFilter> filter;

    @Test
    void listedRoutePasses() {
      assertThat(listed.operations()).containsExactly(LISTED);
      assertThat(BinaryUploadRoutes.binaryRoutes(mappings(baits)))
          .containsExactly("POST " + BINARY_PATH);
      assertThat(BinaryUploadRoutes.conflicts(listed, mappings(baits))).isEmpty();
      assertThat(violations(baits, listed)).isEmpty();
    }

    @Test
    void routeOutsideTheListIsRejected() {
      BinaryUploads empty = new BinaryUploads(List.of());

      assertThat(BinaryUploadRoutes.conflicts(empty, mappings(baits)))
          .containsExactly("route with a BinaryBody outside the list: POST " + BINARY_PATH);
      assertThat(violations(baits, empty))
          .containsExactly(
              "POST "
                  + BINARY_PATH
                  + ": upload reads parameter 1 as BinaryBody in a route outside the list of binary"
                  + " uploads");
    }

    @Test
    void itemWithoutARouteIsRejected() {
      assertThat(conflictsWith(new BinaryUpload("POST", "/v1/test/missing", LIMIT, PDF)))
          .containsExactly(
              "listed upload matches 0 registered routes with a BinaryBody: POST /v1/test/missing");
    }

    @Test
    void itemWithAnotherMethodIsRejected() {
      assertThat(conflictsWith(new BinaryUpload("PUT", BINARY_PATH, LIMIT, PDF)))
          .containsExactly(
              "listed upload matches 0 registered routes with a BinaryBody: PUT " + BINARY_PATH);
    }

    @Test
    void itemOfARouteWithoutTheParameterIsRejected() {
      assertThat(conflictsWith(new BinaryUpload("POST", "/v1/test/qa-body/dto", LIMIT, PDF)))
          .containsExactly(
              "listed upload matches 0 registered routes with a BinaryBody: " + DTO_ROUTE);
    }

    /** O filtro lê a lista injetada, e não uma cópia nem a constante de produção. */
    @Test
    void filterReadsTheSameListAsTheCheck() {
      assertThat(filter.getFilter().binaryUploads()).isSameAs(listed);
    }

    private List<String> conflictsWith(BinaryUpload extra) {
      return BinaryUploadRoutes.conflicts(
          new BinaryUploads(List.of(LISTED, extra)), mappings(baits));
    }
  }

  // Subida do papel api

  @Test
  void apiRoleDoesNotStartWithABinaryRouteOutsideTheList() {
    assertThatThrownBy(() -> start(BinaryBodyController.class).close())
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            "Refusing to start: the binary uploads do not match the registered routes: route with a"
                + " BinaryBody outside the list: POST "
                + BINARY_PATH);
  }

  @Test
  void apiRoleDoesNotStartWithAListedUploadWithoutARoute() {
    assertThatThrownBy(() -> start(ListedUpload.class).close())
        .isInstanceOf(IllegalStateException.class)
        .hasMessage(
            "Refusing to start: the binary uploads do not match the registered routes: listed"
                + " upload matches 0 registered routes with a BinaryBody: POST "
                + BINARY_PATH);
  }

  @Test
  void apiRoleStartsWhenTheListMatchesTheRoutes() {
    try (ConfigurableApplicationContext started =
        start(BinaryBodyController.class, ListedUpload.class)) {
      assertThat(started.isRunning()).isTrue();
    }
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

  /**
   * Lista de teste, no lugar da de produção. Sem anotação de configuração, para entrar só no
   * contexto que a importa.
   */
  static class ListedUpload {

    @Bean
    @Primary
    BinaryUploads listedUpload() {
      return new BinaryUploads(List.of(LISTED));
    }
  }
}
