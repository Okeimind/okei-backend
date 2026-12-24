package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.error.ApiExceptionHandler;
import java.lang.reflect.Method;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.support.DefaultMessageSourceResolvable;
import org.springframework.core.MethodParameter;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.validation.method.MethodValidationResult;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.MatrixVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;

/**
 * Falha de validação de parâmetro pela validação de método do Spring MVC, que entra em uso quando
 * houver um validador de Bean Validation no classpath. O teste monta a exceção direto.
 */
class ParameterValidationMappingTest {

  @Test
  void parameterValidationFailureIsA422NamingTheParameter() throws Exception {
    Method method = Endpoint.class.getDeclaredMethod("list", int.class);
    ParameterValidationResult result =
        new ParameterValidationResult(
            new MethodParameter(method, 0),
            500,
            List.of(new DefaultMessageSourceResolvable(new String[] {"Max.limit", "Max"}, "max")),
            null,
            null,
            null,
            (error, type) -> error);
    HandlerMethodValidationException exception =
        new HandlerMethodValidationException(
            MethodValidationResult.create(new Endpoint(), method, List.of(result)));
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setAttribute(RequestId.ATTRIBUTE, "req-param");

    ResponseEntity<Object> response =
        new ApiExceptionHandler().handleException(exception, new ServletWebRequest(request));

    assertThat(response).isNotNull();
    assertThat(response.getStatusCode().value()).isEqualTo(422);
    assertThat(response.getBody())
        .isEqualTo(
            new ErrorResponse(
                new ErrorDetail(
                    "validation_failed",
                    "Um ou mais campos são inválidos.",
                    List.of(new FieldViolation("page_size", "out_of_range"))),
                "req-param"));
  }

  @Test
  void parameterWithoutABindingNameUsesTheDeclaredName() throws Exception {
    Method method = Endpoint.class.getDeclaredMethod("unnamed", int.class);
    ParameterValidationResult result =
        new ParameterValidationResult(
            new MethodParameter(method, 0),
            0,
            List.of(new DefaultMessageSourceResolvable(new String[] {"Positive"}, "positive")),
            null,
            null,
            null,
            (error, type) -> error);

    ResponseEntity<Object> response =
        new ApiExceptionHandler()
            .handleException(
                new HandlerMethodValidationException(
                    MethodValidationResult.create(new Endpoint(), method, List.of(result))),
                new ServletWebRequest(new MockHttpServletRequest()));

    assertThat(response).isNotNull();
    assertThat(response.getBody())
        .isEqualTo(
            new ErrorResponse(
                new ErrorDetail(
                    "validation_failed",
                    "Um ou mais campos são inválidos.",
                    List.of(new FieldViolation("count", "out_of_range"))),
                null));
  }

  /** O nome público do cookie e da variável de matriz é o da anotação, e não o do código. */
  @ParameterizedTest
  @CsvSource({"cookie, session_hint", "matrix, unit_code"})
  void cookieAndMatrixVariableUseTheNameOfTheAnnotation(String handler, String name)
      throws Exception {
    Method method = Endpoint.class.getDeclaredMethod(handler, String.class);
    ParameterValidationResult result =
        new ParameterValidationResult(
            new MethodParameter(method, 0),
            "x",
            List.of(new DefaultMessageSourceResolvable(new String[] {"Pattern"}, "pattern")),
            null,
            null,
            null,
            (error, type) -> error);

    ResponseEntity<Object> response =
        new ApiExceptionHandler()
            .handleException(
                new HandlerMethodValidationException(
                    MethodValidationResult.create(new Endpoint(), method, List.of(result))),
                new ServletWebRequest(new MockHttpServletRequest()));

    assertThat(response).isNotNull();
    ErrorResponse body = (ErrorResponse) response.getBody();
    assertThat(body).isNotNull();
    assertThat(body.error().fields()).containsExactly(new FieldViolation(name, "invalid_format"));
  }

  static class Endpoint {
    String cookie(@CookieValue("session_hint") String cookieInCode) {
      return cookieInCode;
    }

    String matrix(@MatrixVariable("unit_code") String matrixInCode) {
      return matrixInCode;
    }

    int list(@RequestParam("page_size") int pageSize) {
      return pageSize;
    }

    int unnamed(@RequestParam int count) {
      return count;
    }
  }
}
