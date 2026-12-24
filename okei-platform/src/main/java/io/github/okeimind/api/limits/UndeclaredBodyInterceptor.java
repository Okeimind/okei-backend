package io.github.okeimind.api.limits;

import io.github.okeimind.api.BinaryBody;
import io.github.okeimind.api.error.AccessErrorResponses;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Arrays;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import tools.jackson.databind.json.JsonMapper;

/**
 * Recusa com 400 a requisição com corpo numa operação que não o declara, para o corpo não ser
 * ignorado em silêncio. A operação declara corpo quando o método do controller tem parâmetro
 * {@code @RequestBody} ou {@link BinaryBody}. Roda depois do mapeamento da rota e antes de qualquer
 * método do controller, com a mesma resposta do {@link RequestBodyLimitFilter}, sem registro no
 * log.
 */
final class UndeclaredBodyInterceptor implements HandlerInterceptor {

  private final JsonMapper json;

  UndeclaredBodyInterceptor(JsonMapper json) {
    this.json = json;
  }

  @Override
  public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
      throws IOException {
    if (handler instanceof HandlerMethod method
        && !declaresBody(method)
        && RequestBodies.isPresent(request)) {
      AccessErrorResponses.write(AccessErrorResponses.rejected(request), response, json);
      return false;
    }
    return true;
  }

  private static boolean declaresBody(HandlerMethod method) {
    return Arrays.stream(method.getMethodParameters())
        .anyMatch(parameter ->
            parameter.hasParameterAnnotation(RequestBody.class)
                || BinaryBody.class.isAssignableFrom(parameter.getParameterType()));
  }
}
