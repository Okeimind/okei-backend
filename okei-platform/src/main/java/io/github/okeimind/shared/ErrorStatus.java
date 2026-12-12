package io.github.okeimind.shared;

/** Status HTTP que uma {@link DomainException} pode produzir. */
public enum ErrorStatus {
  BAD_REQUEST(400),
  UNAUTHORIZED(401),
  FORBIDDEN(403),
  NOT_FOUND(404),
  CONFLICT(409),
  UNPROCESSABLE_CONTENT(422),
  TOO_MANY_REQUESTS(429),
  SERVICE_UNAVAILABLE(503);

  private final int httpStatus;

  ErrorStatus(int httpStatus) {
    this.httpStatus = httpStatus;
  }

  public int httpStatus() {
    return httpStatus;
  }
}
