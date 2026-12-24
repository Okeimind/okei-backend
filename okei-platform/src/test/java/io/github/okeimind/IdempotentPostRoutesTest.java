package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;

import archfixtures.idempotentpost.api.BareController;
import archfixtures.idempotentpost.api.EnvelopeController;
import archfixtures.idempotentpost.api.ExchangeController;
import archfixtures.idempotentpost.api.RootController;
import archfixtures.idempotentpost.api.ThingController;
import archfixtures.idempotentpost.signing.web.SigningPageController;
import archfixtures.variablepath.api.LiteralPathController;
import archfixtures.variablepath.api.VariablePathController;
import io.github.okeimind.api.ApiRole;
import io.github.okeimind.shared.TestEnvironments;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.context.NestedTestConfiguration;
import org.springframework.test.context.NestedTestConfiguration.EnclosingConfiguration;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.RequestMappingInfoHandlerMapping;

/**
 * Segunda barreira da regra do {@code POST} idempotente: percorre as rotas que a aplicação de fato
 * registrou, com os métodos HTTP e os caminhos já combinados pelo Spring MVC, e cobra de toda rota
 * que aceita {@code POST} sob {@code /v1/**} a mesma declaração que o {@link
 * IdempotentPostRuleTest} cobra das classes. Pega o que a leitura das anotações não alcançar.
 *
 * <p>Confere também que toda rota registrada começa por texto fixo, como o {@link
 * LiteralFirstSegmentRuleTest} cobra das anotações.
 */
@SpringBootTest(properties = TestEnvironments.OUTSIDE_LOCAL_MODE)
@ApiRole
@Import(IdempotentPostRoutesTest.RouteCheckControl.class)
class IdempotentPostRoutesTest {

  /** Rota de controle, só do papel {@code api}, como toda rota da {@code /v1}. */
  static final String CONTROL_ROUTE = "/v1/test/route-check";

  @Autowired private ApplicationContext context;

  /** Violações das rotas registradas no contexto, no formato do texto da regra. */
  static List<String> violations(ApplicationContext context, Map<String, String> exempt) {
    List<String> found = new ArrayList<>();
    for (RequestMappingInfoHandlerMapping mapping :
        context.getBeansOfType(RequestMappingInfoHandlerMapping.class).values()) {
      for (Map.Entry<RequestMappingInfo, HandlerMethod> route :
          mapping.getHandlerMethods().entrySet()) {
        Set<RequestMethod> methods = route.getKey().getMethodsCondition().getMethods();
        if (!methods.isEmpty() && !methods.contains(RequestMethod.POST)) {
          continue;
        }
        if (route.getKey().getPatternValues().stream().noneMatch(ControllerMappings::isUnderV1)) {
          continue;
        }
        var method = route.getValue().getMethod();
        IdempotentPostRuleTest.violation(method, exempt)
            .ifPresent(text -> found.add(IdempotentPostRuleTest.fullName(method) + " " + text));
      }
    }
    return found;
  }

  private static int routes(ApplicationContext context) {
    return context.getBeansOfType(RequestMappingInfoHandlerMapping.class).values().stream()
        .mapToInt(mapping -> mapping.getHandlerMethods().size())
        .sum();
  }

  /** Todo caminho que o contexto registrou, com as propriedades já resolvidas. */
  static List<String> allPaths(ApplicationContext context) {
    return context.getBeansOfType(RequestMappingInfoHandlerMapping.class).values().stream()
        .flatMap(mapping -> mapping.getHandlerMethods().keySet().stream())
        .flatMap(info -> info.getPatternValues().stream())
        .toList();
  }

  /** Caminhos sob {@code /v1} que o contexto registrou, de qualquer método. */
  static List<String> v1Routes(ApplicationContext context) {
    return allPaths(context).stream().filter(ControllerMappings::isUnderV1).toList();
  }

  /**
   * Caminhos que não começam por texto fixo. A comparação com {@code /v1} das outras conferências
   * só é exata sem eles.
   */
  static List<String> variablePaths(ApplicationContext context) {
    return allPaths(context).stream()
        .filter(path -> !ControllerMappings.startsWithALiteral(path))
        .map(path -> "registered route does not start with a literal segment: " + path)
        .toList();
  }

  /**
   * A checagem percorre as rotas da {@code /v1} de verdade: o contexto sobe no papel {@code api}, o
   * único que as registra, e a rota de controle, que existe só nele, está na lista. Sem o papel, a
   * lista viria vazia e a checagem passaria sem conferir nada.
   */
  @Test
  void routeCheckSeesTheV1RoutesOfTheApiRole() {
    assertThat(context.getEnvironment().getActiveProfiles()).contains("api");
    assertThat(v1Routes(context)).isNotEmpty().contains(CONTROL_ROUTE);
  }

  @Test
  void everyRegisteredPostUnderV1DeclaresIdempotency() {
    assertThat(routes(context)).isPositive();

    assertThat(violations(context, IdempotentPostRuleTest.EXEMPT_POSTS)).isEmpty();
  }

  /** O {@code /error} vem de uma propriedade e precisa resolver para texto fixo. */
  @Test
  void everyRegisteredRouteStartsWithALiteralSegment() {
    assertThat(allPaths(context)).contains("/error", CONTROL_ROUTE);

    assertThat(variablePaths(context)).isEmpty();
  }

  /** As iscas da regra, registradas como controllers: o Spring liga cada uma a {@code POST}. */
  @Nested
  @NestedTestConfiguration(EnclosingConfiguration.OVERRIDE)
  @SpringBootTest(properties = TestEnvironments.OUTSIDE_LOCAL_MODE)
  @ApiRole
  @Import({
    EnvelopeController.class,
    RootController.class,
    BareController.class,
    ThingController.class,
    ExchangeController.class,
    SigningPageController.class
  })
  class RegisteredBaits {

    @Autowired private ApplicationContext baits;

    @Test
    void everyBaitRouteIsRejectedAndTheCompliantOnesPass() {
      List<String> found = violations(baits, IdempotentPostRuleTest.LISTED_BAIT_EXEMPTIONS);

      assertThat(found).containsExactlyInAnyOrderElementsOf(IdempotentPostRuleTest.BAIT_VIOLATIONS);
    }
  }

  /** Rotas que começam por variável, curinga ou expressão, registradas como controllers. */
  @Nested
  @NestedTestConfiguration(EnclosingConfiguration.OVERRIDE)
  @SpringBootTest(properties = TestEnvironments.OUTSIDE_LOCAL_MODE)
  @ApiRole
  @Import({VariablePathController.class, LiteralPathController.class})
  class RegisteredVariablePaths {

    @Autowired private ApplicationContext baits;

    @Test
    void routesWithoutALiteralFirstSegmentAreRejected() {
      String text = "registered route does not start with a literal segment: ";

      assertThat(allPaths(baits)).contains("/v1/x", "/s/{token}");
      assertThat(variablePaths(baits))
          .containsExactlyInAnyOrder(
              text + "/{version:v1}/x", text + "/{segment}/x", text + "/v?/x", text + "/*/x");
    }
  }

  /** Controller da rota de controle: um {@code GET}, que a regra do {@code POST} não cobra. */
  @TestConfiguration(proxyBeanMethods = false)
  @Profile("api")
  @RestController
  static class RouteCheckControl {

    @GetMapping(CONTROL_ROUTE)
    @PreAuthorize("hasAuthority('SCOPE_envelopes:read')")
    String check() {
      return "ok";
    }
  }
}
