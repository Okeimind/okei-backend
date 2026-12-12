package io.github.okeimind.shared;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Corpo de toda resposta de erro da API.
 *
 * <pre>{@code
 * {
 *   "error": {
 *     "code": "validation_failed",
 *     "message": "...",
 *     "fields": [{ "field": "signers[1]", "reason": "email_or_phone_required" }]
 *   },
 *   "request_id": "..."
 * }
 * }</pre>
 *
 * @param error o erro
 * @param requestId o mesmo valor do cabeçalho {@code X-Request-Id} da resposta
 */
public record ErrorResponse(
    ErrorDetail error, @JsonProperty("request_id") @Nullable String requestId) {

  public ErrorResponse {
    Objects.requireNonNull(error, "error");
  }
}
