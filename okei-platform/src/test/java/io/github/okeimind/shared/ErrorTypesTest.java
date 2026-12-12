package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class ErrorTypesTest {

  @ParameterizedTest
  @CsvSource({
    "NotBlank, not_blank",
    "Size, size",
    "typeMismatch, type_mismatch",
    "email_or_phone_required, email_or_phone_required",
    "Email, email",
    "--, invalid",
    "'', invalid"
  })
  void namesBecomeSnakeCase(String name, String expected) {
    assertThat(ErrorCodes.toSnakeCase(name, "invalid")).isEqualTo(expected);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "Validation", "validation-failed", "_x", "x_", "1x", "a b"})
  void codesOutsideSnakeCaseAreRejected(String code) {
    assertThatThrownBy(() -> ErrorCodes.requireValid(code))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void errorResponseSerializesWithTheDocumentedNames() {
    ErrorResponse response =
        new ErrorResponse(
            new ErrorDetail(
                "validation_failed",
                "Signatário sem e-mail e sem telefone.",
                List.of(new FieldViolation("signers[1]", "email_or_phone_required"))),
            "req-1");

    String json = JsonMapper.builder().build().writeValueAsString(response);

    assertThat(json)
        .isEqualTo(
            "{\"error\":{\"code\":\"validation_failed\","
                + "\"message\":\"Signatário sem e-mail e sem telefone.\","
                + "\"fields\":[{\"field\":\"signers[1]\",\"reason\":\"email_or_phone_required\"}]},"
                + "\"request_id\":\"req-1\"}");
  }

  @Test
  void domainExceptionCarriesStatusCodeFieldsAndRetryAfter() {
    DomainException exception =
        new DomainException(
            ErrorStatus.SERVICE_UNAVAILABLE,
            "storage_unavailable",
            "Armazenamento indisponível.",
            List.of(new FieldViolation("file", "unavailable")),
            Duration.ofSeconds(30));

    assertThat(exception.status().httpStatus()).isEqualTo(503);
    assertThat(exception.retryAfter()).contains(Duration.ofSeconds(30));
    assertThat(exception.toErrorDetail())
        .isEqualTo(
            new ErrorDetail(
                "storage_unavailable",
                "Armazenamento indisponível.",
                List.of(new FieldViolation("file", "unavailable"))));
  }

  @Test
  void domainExceptionRejectsInvalidCodeAndNonPositiveRetryAfter() {
    assertThatThrownBy(() -> new DomainException(ErrorStatus.CONFLICT, "Conflict", "x"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            new DomainException(
                ErrorStatus.TOO_MANY_REQUESTS, "rate_limited", "x", List.of(), Duration.ZERO))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void statusesCoverTheDocumentedApiErrors() {
    assertThat(List.of(ErrorStatus.values()))
        .extracting(ErrorStatus::httpStatus)
        .containsExactly(400, 401, 403, 404, 409, 422, 429, 503);
  }

  @Test
  void fieldViolationNeedsAFieldAndASnakeCaseReason() {
    assertThatThrownBy(() -> new FieldViolation(" ", "required"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new FieldViolation("name", "Required"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
