package io.github.okeimind.api.contract;

import io.github.okeimind.api.paging.Listing;
import io.github.okeimind.api.paging.ListingDeclaration;
import io.github.okeimind.api.security.RequiresTargetAccount;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.MethodParameter;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.pattern.PathPattern;

/**
 * Rotas que o Spring MVC registra: método, padrão de caminho e o método do controller. Uma rota sem
 * método declarado vale para todos e sai com o método {@code *}.
 */
final class MvcRoutes {

  static final String ANY_METHOD = "*";

  private static final Pattern SCOPE =
      Pattern.compile("hasAuthority\\('SCOPE_([a-z]+(?::[a-z]+)?)'\\)");

  private MvcRoutes() {}

  /**
   * Uma rota: método, padrão de caminho, o escopo de API declarado no método do controller, se o
   * método exige conta-alvo ({@code @RequiresTargetAccount}), os parâmetros de consulta da listagem
   * declarada com {@link Listing} (nulo quando o método não é listagem) e os nomes lidos por
   * {@code @RequestParam}.
   */
  record Route(
      String method,
      String path,
      String handler,
      @Nullable String scope,
      boolean requiresTarget,
      @Nullable Set<String> listingParameters,
      Set<String> requestParameters) {

    Route(String method, String path, String handler, @Nullable String scope) {
      this(method, path, handler, scope, false, null, Set.of());
    }

    @Override
    public String toString() {
      return method + " " + path + " (" + handler + ")";
    }
  }

  /** Todas as rotas do mapeamento, ordenadas por caminho e método. */
  static List<Route> of(RequestMappingHandlerMapping mapping) {
    List<Route> routes = new ArrayList<>();
    for (Map.Entry<RequestMappingInfo, HandlerMethod> entry :
        mapping.getHandlerMethods().entrySet()) {
      RequestMappingInfo info = entry.getKey();
      HandlerMethod handler = entry.getValue();
      Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
      List<String> names =
          methods.isEmpty() ? List.of(ANY_METHOD) : methods.stream().map(Enum::name).toList();
      String scope = scopeOf(handler);
      boolean requiresTarget =
          AnnotatedElementUtils.hasAnnotation(handler.getMethod(), RequiresTargetAccount.class)
              || AnnotatedElementUtils.hasAnnotation(
                  handler.getBeanType(), RequiresTargetAccount.class);
      String handlerName =
          handler.getBeanType().getSimpleName() + "." + handler.getMethod().getName();
      Set<String> listing = listingParameters(handler);
      Set<String> requestParameters = requestParameters(handler);
      for (String path : paths(info)) {
        for (String method : names) {
          routes.add(
              new Route(
                  method, path, handlerName, scope, requiresTarget, listing, requestParameters));
        }
      }
    }
    routes.sort(Comparator.comparing(Route::path).thenComparing(Route::method));
    return routes;
  }

  /** Parâmetros de consulta da listagem declarada no método; nulo quando não há listagem. */
  private static @Nullable Set<String> listingParameters(HandlerMethod handler) {
    for (MethodParameter parameter : handler.getMethodParameters()) {
      Listing listing = parameter.getParameterAnnotation(Listing.class);
      if (listing != null) {
        return ListingDeclaration.of(listing).queryParameters();
      }
    }
    return null;
  }

  /** Nomes lidos por {@code @RequestParam}, fora da declaração da listagem. */
  private static Set<String> requestParameters(HandlerMethod handler) {
    Set<String> names = new TreeSet<>();
    for (MethodParameter parameter : handler.getMethodParameters()) {
      RequestParam annotation = parameter.getParameterAnnotation(RequestParam.class);
      if (annotation != null) {
        String name = !annotation.name().isEmpty() ? annotation.name() : annotation.value();
        if (name.isEmpty()) {
          parameter.initParameterNameDiscovery(new DefaultParameterNameDiscoverer());
          name = String.valueOf(parameter.getParameterName());
        }
        names.add(name);
      }
    }
    return names;
  }

  private static List<String> paths(RequestMappingInfo info) {
    if (info.getPathPatternsCondition() != null) {
      return info.getPathPatternsCondition().getPatterns().stream()
          .map(PathPattern::getPatternString)
          .toList();
    }
    return List.copyOf(info.getPatternValues());
  }

  /** O escopo de {@code @PreAuthorize("hasAuthority('SCOPE_...')")} do método ou da classe. */
  private static @Nullable String scopeOf(HandlerMethod handler) {
    PreAuthorize annotation =
        AnnotatedElementUtils.findMergedAnnotation(handler.getMethod(), PreAuthorize.class);
    if (annotation == null) {
      annotation =
          AnnotatedElementUtils.findMergedAnnotation(handler.getBeanType(), PreAuthorize.class);
    }
    if (annotation == null) {
      return null;
    }
    Matcher matcher = SCOPE.matcher(annotation.value().strip());
    return matcher.matches() ? matcher.group(1) : null;
  }
}
