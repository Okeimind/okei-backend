package io.github.okeimind.api.security;

import io.github.okeimind.api.error.AccessErrorResponses;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.firewall.RequestRejectedException;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import tools.jackson.databind.json.JsonMapper;

/**
 * Ponto de entrada, tratador de acesso negado e tratador do firewall. Todos escrevem pelo {@link
 * AccessErrorResponses}, sem registro no log e sem a mensagem da exceção.
 */
final class AccessErrorWriters {

  private AccessErrorWriters() {}

  /** 401 com {@code WWW-Authenticate: Bearer}, para a cadeia da API. */
  static AuthenticationEntryPoint unauthorized(JsonMapper json) {
    return (HttpServletRequest request, HttpServletResponse response, AuthenticationException e) ->
        AccessErrorResponses.write(AccessErrorResponses.unauthorized(request), response, json);
  }

  /** 403, para a cadeia da API. */
  static AccessDeniedHandler forbidden(JsonMapper json) {
    return (HttpServletRequest request, HttpServletResponse response, AccessDeniedException e) ->
        AccessErrorResponses.write(AccessErrorResponses.forbidden(request), response, json);
  }

  /** 404, para o que nenhuma cadeia declarou. */
  static NotFound notFound(JsonMapper json) {
    return new NotFound(json);
  }

  /** 400, para a requisição recusada pelo firewall do Spring Security. */
  static RequestRejectedHandler rejected(JsonMapper json) {
    return (HttpServletRequest request, HttpServletResponse response, RequestRejectedException e) ->
        AccessErrorResponses.write(AccessErrorResponses.rejected(request), response, json);
  }

  /** Responde 404 tanto sem autenticação quanto com acesso negado. */
  static final class NotFound implements AuthenticationEntryPoint, AccessDeniedHandler {

    private final JsonMapper json;

    private NotFound(JsonMapper json) {
      this.json = json;
    }

    @Override
    public void commence(
        HttpServletRequest request, HttpServletResponse response, AuthenticationException e)
        throws IOException {
      AccessErrorResponses.write(AccessErrorResponses.notFound(request), response, json);
    }

    @Override
    public void handle(
        HttpServletRequest request, HttpServletResponse response, AccessDeniedException e)
        throws IOException {
      AccessErrorResponses.write(AccessErrorResponses.notFound(request), response, json);
    }
  }
}
