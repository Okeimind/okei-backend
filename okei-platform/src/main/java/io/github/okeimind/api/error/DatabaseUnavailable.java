package io.github.okeimind.api.error;

import io.github.okeimind.shared.DatabaseConnectionLoss;
import io.github.okeimind.shared.ErrorResponse;
import io.github.okeimind.shared.TemporarilyUnavailable;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * A resposta quando o banco não atende a requisição a tempo: 503 com {@code Retry-After}, no lugar
 * do 500. Vale para a espera vencida por uma conexão do pool, para a conexão que caiu ou não abriu
 * e para a chave do keystore presa por uma manutenção. A requisição pode ter sido gravada: a queda
 * também acontece depois do {@code COMMIT}.
 */
public final class DatabaseUnavailable {

  static final String RETRY_AFTER_SECONDS = "1";

  private static final Logger LOG = LoggerFactory.getLogger(DatabaseUnavailable.class);

  private DatabaseUnavailable() {}

  public static boolean causes(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof TemporarilyUnavailable dependency) {
        return dependency.isTemporarilyUnavailable();
      }
    }
    return DatabaseConnectionLoss.in(failure).isPresent();
  }

  /** Registra só a classe da falha: a mensagem do driver traz o endereço do banco. */
  public static ResponseEntity<ErrorResponse> respond(
      HttpServletRequest request, Throwable failure) {
    LOG.error("Database unavailable: {}", failure.getClass().getName());
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
        .header(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS)
        .contentType(MediaType.APPLICATION_JSON)
        .body(ErrorResponses.forStatus(request, HttpStatus.SERVICE_UNAVAILABLE.value()));
  }
}
