package io.github.okeimind.api.ratelimit;

import io.github.okeimind.shared.PublicRouteClass;
import io.github.okeimind.shared.PublicRouteLimit;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.server.PathContainer;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;

/**
 * Classe de limite da rota que vai atender a requisição, pela mesma tabela de rotas do Spring MVC e
 * antes do despacho. Só a rota de controller com {@link PublicRouteLimit} tem classe: o recurso
 * estático, a rota sem a anotação e o caminho sem rota não têm.
 */
final class PublicRoutes {

  private final Supplier<RequestMappingHandlerMapping> mapping;

  /** Os caminhos das rotas com classe, lidos uma vez: fora deles, a rota nem é procurada. */
  private volatile @Nullable List<PathPattern> limitedPaths;

  PublicRoutes(Supplier<RequestMappingHandlerMapping> mapping) {
    this.mapping = Objects.requireNonNull(mapping, "mapping");
  }

  @Nullable PublicRouteClass classOf(HttpServletRequest request) {
    RequestMappingHandlerMapping routes = mapping.get();
    List<PathPattern> limited = paths(routes);
    if (limited.isEmpty()) {
      return null;
    }
    Lookup lookup = new Lookup(request);
    try {
      PathContainer path = ServletRequestPathUtils.parseAndCache(lookup).pathWithinApplication();
      if (limited.stream().noneMatch(pattern -> pattern.matches(path))) {
        return null;
      }
      HandlerExecutionChain chain = routes.getHandler(lookup);
      return chain != null && chain.getHandler() instanceof HandlerMethod method
          ? classOf(method)
          : null;
    } catch (Exception noRoute) {
      // Caminho ilegível, ou método ou tipo que a rota não aceita: a mesma procura, no despacho,
      // termina no mesmo erro sem chamar o controller.
      return null;
    }
  }

  private static @Nullable PublicRouteClass classOf(HandlerMethod method) {
    PublicRouteLimit limit =
        AnnotatedElementUtils.findMergedAnnotation(method.getMethod(), PublicRouteLimit.class);
    return limit == null ? null : limit.value();
  }

  private List<PathPattern> paths(RequestMappingHandlerMapping routes) {
    List<PathPattern> known = limitedPaths;
    if (known == null) {
      known =
          routes.getHandlerMethods().entrySet().stream()
              .filter(route -> classOf(route.getValue()) != null)
              .map(Map.Entry::getKey)
              .map(RequestMappingInfo::getPathPatternsCondition)
              .filter(Objects::nonNull)
              .flatMap(condition -> condition.getPatterns().stream())
              .toList();
      limitedPaths = known;
    }
    return known;
  }

  /** A procura da rota grava atributos na requisição; eles ficam aqui e não chegam ao despacho. */
  private static final class Lookup extends HttpServletRequestWrapper {

    private final Map<String, @Nullable Object> own = new HashMap<>();

    Lookup(HttpServletRequest request) {
      super(request);
    }

    @Override
    public @Nullable Object getAttribute(String name) {
      return own.containsKey(name) ? own.get(name) : super.getAttribute(name);
    }

    @Override
    public void setAttribute(String name, @Nullable Object value) {
      own.put(name, value);
    }

    @Override
    public void removeAttribute(String name) {
      own.put(name, null);
    }
  }
}
