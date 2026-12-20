package io.github.okeimind.api.error;

import io.github.okeimind.shared.ErrorResponse;
import io.github.okeimind.shared.FieldViolation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.json.JsonMapper;

/**
 * Montador único das respostas escritas pelos filtros da API: 400 do firewall, 401 de credencial
 * ausente ou inválida, 403 de acesso negado, 404 de recurso que a credencial não enxerga, 413 de
 * corpo acima do teto e 422 da conta-alvo.
 *
 * <p>O ponto de entrada, o tratador de acesso negado e o filtro de chave escrevem a resposta pelo
 * {@link #write}; os dois {@code @ExceptionHandler} do {@link ApiExceptionHandler} devolvem a mesma
 * {@link ResponseEntity}. Assim o corpo e os cabeçalhos são iguais pelos dois caminhos. Nenhum
 * método registra nada no log e nenhum usa valor da requisição além do request id.
 */
public final class AccessErrorResponses {

  /** Esquema do {@code WWW-Authenticate} do 401. */
  public static final String BEARER = "Bearer";

  private AccessErrorResponses() {}

  /** 400 no modelo de erro, para a requisição recusada pelo firewall. */
  public static ResponseEntity<ErrorResponse> rejected(HttpServletRequest request) {
    return entity(request, 400, Map.of());
  }

  /** 401 com {@code WWW-Authenticate: Bearer}. */
  public static ResponseEntity<ErrorResponse> unauthorized(HttpServletRequest request) {
    return entity(request, 401, Map.of(HttpHeaders.WWW_AUTHENTICATE, BEARER));
  }

  /** 403 no modelo de erro. */
  public static ResponseEntity<ErrorResponse> forbidden(HttpServletRequest request) {
    return entity(request, 403, Map.of());
  }

  /** 404 no modelo de erro, igual ao de um recurso que não existe. */
  public static ResponseEntity<ErrorResponse> notFound(HttpServletRequest request) {
    return entity(request, 404, Map.of());
  }

  /** 413 {@code payload_too_large}, sem campos. */
  public static ResponseEntity<ErrorResponse> payloadTooLarge(HttpServletRequest request) {
    return entity(request, 413, Map.of());
  }

  /** 422 {@code validation_failed} com um item, no parâmetro {@code field}. */
  public static ResponseEntity<ErrorResponse> invalidParameter(
      HttpServletRequest request, String field, String reason) {
    return ResponseEntity.status(422)
        .contentType(MediaType.APPLICATION_JSON)
        .body(ErrorResponses.validation(request, List.of(new FieldViolation(field, reason)), 1));
  }

  /**
   * Escreve a resposta direto no {@link HttpServletResponse}, fora do Spring MVC, com o mesmo corpo
   * JSON e os mesmos cabeçalhos que o MVC escreveria.
   */
  public static void write(
      ResponseEntity<ErrorResponse> entity, HttpServletResponse response, JsonMapper json)
      throws IOException {
    if (response.isCommitted()) {
      return;
    }
    response.resetBuffer();
    response.setStatus(entity.getStatusCode().value());
    entity
        .getHeaders()
        .forEach((name, values) -> {
          if (!HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(name)) {
            values.forEach(value -> response.addHeader(name, value));
          }
        });
    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
    byte[] body = json.writeValueAsBytes(entity.getBody());
    response.setContentLength(body.length);
    response.getOutputStream().write(body);
    response.flushBuffer();
  }

  private static ResponseEntity<ErrorResponse> entity(
      HttpServletRequest request, int status, Map<String, String> headers) {
    HttpHeaders httpHeaders = new HttpHeaders();
    headers.forEach((name, value) -> httpHeaders.put(name, List.of(value)));
    return ResponseEntity.status(status)
        .headers(httpHeaders)
        .contentType(MediaType.APPLICATION_JSON)
        .body(ErrorResponses.forStatus(request, status));
  }
}
