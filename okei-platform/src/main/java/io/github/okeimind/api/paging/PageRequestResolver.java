package io.github.okeimind.api.paging;

import io.github.okeimind.iam.RequestActor;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;
import org.springframework.core.MethodParameter;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/**
 * Resolve o parâmetro {@link PageRequest} do método do controller com a declaração de {@link
 * Listing} e o escopo do ator autenticado. Todo parâmetro desse tipo passa por aqui: sem a
 * anotação, ou sem ator, a chamada falha com erro do servidor, porque é falha de código, e nenhum
 * valor da consulta é lido. A recusa da consulta sai pelo {@code ApiExceptionHandler}.
 */
final class PageRequestResolver implements HandlerMethodArgumentResolver {

  private final Optional<Paging> paging;
  private final Map<MethodParameter, ListingDeclaration> declarations = new ConcurrentHashMap<>();

  PageRequestResolver(Optional<Paging> paging) {
    this.paging = paging;
  }

  @Override
  public boolean supportsParameter(MethodParameter parameter) {
    return PageRequest.class.equals(parameter.getParameterType());
  }

  @Override
  public PageRequest resolveArgument(
      MethodParameter parameter,
      @Nullable ModelAndViewContainer container,
      NativeWebRequest webRequest,
      @Nullable WebDataBinderFactory binderFactory) {
    ListingDeclaration listing =
        declarations.computeIfAbsent(parameter, PageRequestResolver::declare);
    Paging reader =
        paging.orElseThrow(() ->
            new IllegalStateException(
                "Listing called without a paging cursor key; see okei.api.paging.cursor-key"));
    HttpServletRequest request =
        Objects.requireNonNull(
            webRequest.getNativeRequest(HttpServletRequest.class), "servlet request");
    return reader.read(request.getQueryString(), listing, actor().scope());
  }

  private static ListingDeclaration declare(MethodParameter parameter) {
    Listing listing = parameter.getParameterAnnotation(Listing.class);
    if (listing == null) {
      throw new IllegalStateException(
          "PageRequest parameter without @Listing in " + parameter.getExecutable());
    }
    return ListingDeclaration.of(listing);
  }

  private static RequestActor actor() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication != null && authentication.getPrincipal() instanceof RequestActor actor) {
      return actor;
    }
    throw new IllegalStateException("Listing called without an authenticated api actor");
  }
}
