package io.github.okeimind.api.error;

import io.github.okeimind.shared.ErrorCodes;
import io.github.okeimind.shared.ErrorDetail;
import io.github.okeimind.shared.ErrorResponse;
import io.github.okeimind.shared.FieldViolation;
import io.github.okeimind.shared.RequestId;
import jakarta.servlet.ServletRequest;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;

/** Monta o {@link ErrorResponse} a partir de um status HTTP ou de campos inválidos. */
final class ErrorResponses {

  static final String VALIDATION_MESSAGE = "Um ou mais campos são inválidos.";

  private ErrorResponses() {}

  static ErrorResponse of(ServletRequest request, ErrorDetail detail) {
    return new ErrorResponse(detail, RequestId.of(request).orElse(null));
  }

  static ErrorResponse validation(ServletRequest request, List<FieldViolation> fields) {
    return of(request, new ErrorDetail(ErrorCodes.VALIDATION_FAILED, VALIDATION_MESSAGE, fields));
  }

  /**
   * Erro sem código próprio, só com o status. O código é o nome do status em snake_case (por
   * exemplo {@code not_found} e {@code method_not_allowed}). O 503 vira {@code service_unavailable}
   * e os demais 5xx viram {@code internal_error}.
   */
  static ErrorResponse forStatus(ServletRequest request, int status) {
    return of(request, new ErrorDetail(codeFor(status), messageFor(status), List.of()));
  }

  static String codeFor(int status) {
    if (status == 503) {
      return "service_unavailable";
    }
    if (status < 400 || status >= 500) {
      return ErrorCodes.INTERNAL_ERROR;
    }
    HttpStatus known = HttpStatus.resolve(status);
    return known == null ? "bad_request" : known.name().toLowerCase(Locale.ROOT);
  }

  private static String messageFor(int status) {
    return switch (status) {
      case 400 -> "Requisição inválida.";
      case 401 -> "Credencial ausente ou inválida.";
      case 403 -> "Acesso negado.";
      case 404 -> "Recurso não encontrado.";
      case 405 -> "Método não permitido para este recurso.";
      case 406 -> "Formato de resposta não suportado.";
      case 409 -> "Conflito com o estado atual do recurso.";
      case 413 -> "Requisição grande demais.";
      case 415 -> "Tipo de conteúdo não suportado.";
      case 429 -> "Limite de requisições excedido.";
      case 503 -> "Serviço indisponível no momento.";
      default -> status >= 500 ? "Erro interno do servidor." : "Requisição inválida.";
    };
  }
}
