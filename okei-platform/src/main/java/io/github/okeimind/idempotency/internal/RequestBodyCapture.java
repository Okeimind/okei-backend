package io.github.okeimind.idempotency.internal;

import io.github.okeimind.idempotency.Idempotent;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import org.jspecify.annotations.Nullable;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

/**
 * Lê uma vez o corpo de um método {@link Idempotent}, guarda os bytes num atributo da requisição
 * para o hash do pedido e entrega os mesmos bytes ao conversor. Não grava o corpo em lugar nenhum.
 */
@ControllerAdvice
final class RequestBodyCapture extends RequestBodyAdviceAdapter {

  private static final String ATTRIBUTE = RequestBodyCapture.class.getName() + ".body";

  @Override
  public boolean supports(
      MethodParameter parameter,
      Type targetType,
      Class<? extends HttpMessageConverter<?>> converterType) {
    return parameter.hasMethodAnnotation(Idempotent.class);
  }

  @Override
  public HttpInputMessage beforeBodyRead(
      HttpInputMessage message,
      MethodParameter parameter,
      Type targetType,
      Class<? extends HttpMessageConverter<?>> converterType)
      throws IOException {
    byte[] body;
    try (InputStream in = message.getBody()) {
      body = in.readAllBytes();
    }
    RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
    if (attributes != null) {
      attributes.setAttribute(ATTRIBUTE, body, RequestAttributes.SCOPE_REQUEST);
    }
    HttpHeaders headers = message.getHeaders();
    return new HttpInputMessage() {
      @Override
      public InputStream getBody() {
        return new ByteArrayInputStream(body);
      }

      @Override
      public HttpHeaders getHeaders() {
        return headers;
      }
    };
  }

  /** Corpo lido para o método, ou nulo quando o método não leu corpo. */
  static byte @Nullable [] bodyOf(HttpServletRequest request) {
    return request.getAttribute(ATTRIBUTE) instanceof byte[] body ? body : null;
  }
}
