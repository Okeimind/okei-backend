package io.github.okeimind.shared;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Erro de negócio com código estável. O módulo {@code api} converte a exceção no {@link
 * ErrorResponse}, com o status de {@link #status()} e, quando houver, o cabeçalho {@code
 * Retry-After}.
 */
public class DomainException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  private final ErrorStatus status;
  private final String code;
  private final List<FieldViolation> fields;
  private final @Nullable Duration retryAfter;

  public DomainException(ErrorStatus status, String code, String message) {
    this(status, code, message, List.of(), null);
  }

  public DomainException(
      ErrorStatus status,
      String code,
      String message,
      List<FieldViolation> fields,
      @Nullable Duration retryAfter) {
    super(Objects.requireNonNull(message, "message"));
    this.status = Objects.requireNonNull(status, "status");
    this.code = ErrorCodes.requireValid(code);
    this.fields = List.copyOf(fields);
    if (retryAfter != null && (retryAfter.isNegative() || retryAfter.isZero())) {
      throw new IllegalArgumentException("retryAfter must be positive");
    }
    this.retryAfter = retryAfter;
  }

  public ErrorStatus status() {
    return status;
  }

  public String code() {
    return code;
  }

  public List<FieldViolation> fields() {
    return fields;
  }

  /** Tempo de espera sugerido ao cliente, para os status 429 e 503. */
  public Optional<Duration> retryAfter() {
    return Optional.ofNullable(retryAfter);
  }

  /** Corpo de erro desta exceção. */
  public ErrorDetail toErrorDetail() {
    return new ErrorDetail(code, getMessage(), fields);
  }

  @Override
  public String getMessage() {
    return Objects.requireNonNull(super.getMessage());
  }
}
