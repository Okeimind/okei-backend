package io.github.okeimind.api.error;

import io.github.okeimind.api.ApiLimits;
import io.github.okeimind.api.json.BodyFieldsException;
import io.github.okeimind.api.json.FieldNames;
import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.ErrorResponse;
import io.github.okeimind.shared.FieldViolation;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.apache.tomcat.util.http.InvalidParameterException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.firewall.RequestRejectedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import tools.jackson.core.JacksonException;
import tools.jackson.core.exc.InputCoercionException;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Converte toda exceção que chega ao Spring MVC no {@link ErrorResponse}.
 *
 * <ul>
 *   <li>Corpo ou parâmetro inválido: 422 com {@code validation_failed} e os campos em {@code
 *       fields}. Os das regras de campo saem do {@link ValidationFields}: o nome do JSON, sem a
 *       chave de mapa, que vem do cliente, um item por campo e a ordem do esquema.
 *   <li>Corpo com campo desconhecido, nome repetido ou valor de tipo errado (inclusive número com
 *       fração em campo inteiro e número fora da faixa do tipo): 422 com {@code validation_failed},
 *       um item por campo, na ordem do corpo, com o motivo {@code unknown_field}, {@code
 *       duplicate_field} ou {@code invalid_format}. O nome passa pelo {@link FieldNames}, e o valor
 *       nunca volta. JSON malformado e corpo vazio continuam 400.
 *   <li>A lista {@code fields} de toda resposta tem no máximo o teto de {@link ApiLimits}; acima
 *       dele, a lista é cortada pelo {@link ErrorResponses} e sai {@code fields_truncated: true}.
 *   <li>Corpo acima do teto recusado pelo parser ({@code maxDocumentLength}, a segunda barreira
 *       depois do filtro): 413 com {@code payload_too_large}, sem registro no log.
 *   <li>{@link DomainException}: o status, o código e os campos da exceção, com {@code Retry-After}
 *       quando ela traz um.
 *   <li>Parâmetro que o Tomcat não consegue ler (percent-encoding inválido, parâmetros demais): o
 *       status 4xx que o Tomcat indica, ou 400, sem registro no log, porque o erro é do cliente.
 *   <li>{@code AuthenticationException}: 401 com {@code WWW-Authenticate: Bearer}; {@code
 *       AccessDeniedException}, inclusive a da segurança de método: 403. Os dois pelo {@link
 *       AccessErrorResponses}, sem registro no log.
 *   <li>Valor recusado pelo firewall do Spring Security na leitura, depois da cadeia de filtros:
 *       400 {@code bad_request}, sem registro no log.
 *   <li>Demais exceções do Spring MVC: o status delas e um código derivado do status.
 *   <li>Banco que não atende a tempo: 503 com {@code Retry-After}, pelo {@link
 *       DatabaseUnavailable}.
 *   <li>Qualquer outra exceção: 500 com {@code internal_error}, registrada no log.
 * </ul>
 */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

  private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);

  private final int maxFields;
  private final ValidationFields fields;

  /** Com os tetos padrão e sem motivo próprio. */
  public ApiExceptionHandler() {
    this(ApiLimits.defaults(), JsonMapper.builder().build(), List.of());
  }

  @Autowired
  ApiExceptionHandler(ApiLimits limits, JsonMapper json, ObjectProvider<OwnReason> ownReasons) {
    this(limits, json, ownReasons.stream().toList());
  }

  private ApiExceptionHandler(ApiLimits limits, JsonMapper json, List<OwnReason> ownReasons) {
    this.maxFields = limits.maxErrorFields();
    this.fields = new ValidationFields(json, ownReasons);
  }

  @ExceptionHandler(DomainException.class)
  ResponseEntity<ErrorResponse> handleDomainException(
      DomainException exception, HttpServletRequest request) {
    return AccessErrorResponses.domain(request, exception, maxFields);
  }

  @ExceptionHandler(InvalidParameterException.class)
  ResponseEntity<ErrorResponse> handleInvalidParameter(
      InvalidParameterException exception, HttpServletRequest request) {
    int code = exception.getErrorCode();
    int status = code >= 400 && code < 500 ? code : HttpStatus.BAD_REQUEST.value();
    return respond(
        ErrorResponses.forStatus(request, status),
        new HttpHeaders(),
        HttpStatusCode.valueOf(status));
  }

  /**
   * Credencial ausente ou inválida que chega ao MVC: 401 com {@code WWW-Authenticate: Bearer}, sem
   * registro no log. Mais específico que o de {@link Exception}, o Spring o escolhe antes dele.
   */
  @ExceptionHandler(AuthenticationException.class)
  ResponseEntity<ErrorResponse> handleAuthentication(
      AuthenticationException exception, HttpServletRequest request) {
    return AccessErrorResponses.unauthorized(request);
  }

  /**
   * Acesso negado que chega ao MVC, inclusive a {@code AuthorizationDeniedException} da segurança
   * de método (escopo da rota): 403, sem registro no log.
   */
  @ExceptionHandler(AccessDeniedException.class)
  ResponseEntity<ErrorResponse> handleAccessDenied(
      AccessDeniedException exception, HttpServletRequest request) {
    return AccessErrorResponses.forbidden(request);
  }

  /**
   * Valor que o firewall do Spring Security recusa só quando é lido, depois da cadeia de filtros,
   * como um cabeçalho com controle C1: 400, a mesma resposta da recusa na entrada, sem registro no
   * log, porque o erro é do cliente. A recusa na entrada continua com o {@code
   * RequestRejectedHandler}.
   */
  @ExceptionHandler(RequestRejectedException.class)
  ResponseEntity<ErrorResponse> handleRequestRejected(
      RequestRejectedException exception, HttpServletRequest request) {
    return AccessErrorResponses.rejected(request);
  }

  @ExceptionHandler(Exception.class)
  ResponseEntity<ErrorResponse> handleUnexpected(Exception exception, HttpServletRequest request) {
    if (DatabaseUnavailable.causes(exception)) {
      return DatabaseUnavailable.respond(request, exception);
    }
    LOG.error("Unhandled exception", exception);
    return respond(
        ErrorResponses.forStatus(request, 500),
        new HttpHeaders(),
        HttpStatus.INTERNAL_SERVER_ERROR);
  }

  @Override
  protected @Nullable ResponseEntity<Object> handleMethodArgumentNotValid(
      MethodArgumentNotValidException exception,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    return validationFailed(fields.of(exception), headers, request);
  }

  @Override
  protected @Nullable ResponseEntity<Object> handleHandlerMethodValidationException(
      HandlerMethodValidationException exception,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    if (exception.isForReturnValue()) {
      return invalidReturnValue(exception, headers, request);
    }
    return validationFailed(fields.of(exception), headers, request);
  }

  /**
   * O valor que o controller devolveu não cumpre a regra dele: a falha é do servidor, e a resposta
   * é o 500 comum. O log leva só a operação e o tipo da falha, porque a exceção traz o nome do
   * método e a mensagem da restrição.
   */
  private ResponseEntity<Object> invalidReturnValue(
      HandlerMethodValidationException exception, HttpHeaders headers, WebRequest request) {
    HttpServletRequest servlet = servletRequest(request);
    LOG.error(
        "Invalid return value in {} {}: {}",
        servlet.getMethod(),
        servlet.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE),
        exception.getClass().getSimpleName());
    return respond(
        ErrorResponses.forStatus(servlet, 500), headers, HttpStatus.INTERNAL_SERVER_ERROR);
  }

  @Override
  protected @Nullable ResponseEntity<Object> handleMissingServletRequestParameter(
      MissingServletRequestParameterException exception,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    return validationFailed(
        List.of(new FieldViolation(exception.getParameterName(), FieldReasons.REQUIRED)),
        headers,
        request);
  }

  @Override
  protected @Nullable ResponseEntity<Object> handleHttpMessageNotReadable(
      HttpMessageNotReadableException exception,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    HttpServletRequest servlet = servletRequest(request);
    if (PayloadTooLarge.isDocumentTooLong(exception)) {
      return respond(ErrorResponses.forStatus(servlet, 413), headers, HttpStatus.CONTENT_TOO_LARGE);
    }
    List<FieldViolation> fields = bodyFields(exception.getCause());
    if (fields.isEmpty()) {
      return super.handleHttpMessageNotReadable(exception, headers, status, request);
    }
    return validationFailed(fields, headers, request);
  }

  /** Campos do corpo recusados pela leitura estrita; vazio quando o erro não é de um campo. */
  private static List<FieldViolation> bodyFields(@Nullable Throwable cause) {
    if (cause instanceof BodyFieldsException refused) {
      return refused.fields().stream()
          .map(field -> new FieldViolation(FieldNames.forResponse(field.path()), field.reason()))
          .toList();
    }
    if (cause instanceof JacksonException value
        && (value instanceof MismatchedInputException || value instanceof InputCoercionException)
        && !value.getPath().isEmpty()) {
      return List.of(
          new FieldViolation(FieldNames.forResponse(pathOf(value)), FieldReasons.INVALID_FORMAT));
    }
    return List.of();
  }

  /**
   * Caminho do campo no formato {@code lista[1].nome}, com {@code []} no lugar da chave de mapa.
   */
  private static String pathOf(JacksonException exception) {
    StringBuilder path = new StringBuilder();
    for (var reference : exception.getPath()) {
      String name = reference.getPropertyName();
      if (name != null && isMap(reference.from())) {
        path.append("[]");
      } else if (name != null) {
        if (!path.isEmpty()) {
          path.append('.');
        }
        path.append(name);
      } else if (reference.getIndex() >= 0) {
        path.append('[').append(reference.getIndex()).append(']');
      }
    }
    return path.toString();
  }

  /** O Jackson guarda o mapa em leitura, ou a classe dele, em cada passo do caminho. */
  private static boolean isMap(@Nullable Object owner) {
    return owner instanceof Map
        || owner instanceof Class<?> type && Map.class.isAssignableFrom(type);
  }

  @Override
  protected @Nullable ResponseEntity<Object> handleTypeMismatch(
      TypeMismatchException exception,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    String name = exception.getPropertyName();
    if (name == null) {
      return super.handleTypeMismatch(exception, headers, status, request);
    }
    return validationFailed(
        List.of(new FieldViolation(name, FieldReasons.INVALID_FORMAT)), headers, request);
  }

  @Override
  protected ResponseEntity<Object> handleExceptionInternal(
      Exception exception,
      @Nullable Object body,
      HttpHeaders headers,
      HttpStatusCode statusCode,
      WebRequest request) {
    if (statusCode.is5xxServerError()) {
      LOG.error("Request failed with status {}", statusCode.value(), exception);
    }
    return respond(
        ErrorResponses.forStatus(servletRequest(request), statusCode.value()), headers, statusCode);
  }

  private ResponseEntity<Object> validationFailed(
      List<FieldViolation> fields, HttpHeaders headers, WebRequest request) {
    return respond(
        ErrorResponses.validation(servletRequest(request), fields, maxFields),
        headers,
        HttpStatus.UNPROCESSABLE_CONTENT);
  }

  private static <T> ResponseEntity<T> respond(
      ErrorResponse body, HttpHeaders headers, HttpStatusCode status) {
    @SuppressWarnings("unchecked")
    T typed = (T) body;
    return ResponseEntity.status(status)
        .headers(headers)
        .contentType(MediaType.APPLICATION_JSON)
        .body(typed);
  }

  private static HttpServletRequest servletRequest(WebRequest request) {
    HttpServletRequest servlet =
        request instanceof NativeWebRequest nativeRequest
            ? nativeRequest.getNativeRequest(HttpServletRequest.class)
            : null;
    if (servlet == null) {
      throw new IllegalStateException("Error handling requires a servlet request");
    }
    return servlet;
  }
}
