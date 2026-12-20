package io.github.okeimind.api.error;

import io.github.okeimind.shared.ErrorCodes;
import io.github.okeimind.shared.ErrorDetail;
import io.github.okeimind.shared.ErrorResponse;
import io.github.okeimind.shared.FieldViolation;
import io.github.okeimind.shared.RequestId;
import jakarta.servlet.ServletRequest;
import java.util.List;
import java.util.Map;

/**
 * Monta o {@link ErrorResponse} a partir de um status HTTP ou de campos inválidos. É o ponto único
 * do corte da lista {@code fields}: toda resposta de erro passa por {@link #of}, que deixa no
 * máximo o teto de itens, na ordem recebida, e marca {@code fields_truncated} quando corta.
 */
public final class ErrorResponses {

  static final String VALIDATION_MESSAGE = "Um ou mais campos são inválidos.";

  /** Teto padrão de itens em {@code fields}, o mesmo da propriedade {@code okei.api}. */
  static final int DEFAULT_MAX_FIELDS = 20;

  /**
   * Código de cada status que a aplicação responde sem código próprio. Lista fechada: outro 4xx sai
   * como {@code bad_request} e outro 5xx, como {@code internal_error}.
   */
  public static final Map<Integer, String> CODES_BY_STATUS =
      Map.ofEntries(
          Map.entry(400, "bad_request"),
          Map.entry(401, "unauthorized"),
          Map.entry(403, "forbidden"),
          Map.entry(404, "not_found"),
          Map.entry(405, "method_not_allowed"),
          Map.entry(406, "not_acceptable"),
          Map.entry(409, "conflict"),
          Map.entry(413, ErrorCodes.PAYLOAD_TOO_LARGE),
          Map.entry(415, "unsupported_media_type"),
          Map.entry(422, ErrorCodes.VALIDATION_FAILED),
          Map.entry(429, "rate_limited"),
          Map.entry(500, ErrorCodes.INTERNAL_ERROR),
          Map.entry(503, "service_unavailable"));

  private ErrorResponses() {}

  /** O erro com a lista {@code fields} cortada no teto padrão. */
  static ErrorResponse of(ServletRequest request, ErrorDetail detail) {
    return of(request, detail, DEFAULT_MAX_FIELDS);
  }

  /** O erro com a lista {@code fields} cortada em {@code maxFields} itens. */
  static ErrorResponse of(ServletRequest request, ErrorDetail detail, int maxFields) {
    return new ErrorResponse(cut(detail, maxFields), RequestId.of(request).orElse(null));
  }

  static ErrorResponse validation(
      ServletRequest request, List<FieldViolation> fields, int maxFields) {
    return of(
        request,
        new ErrorDetail(ErrorCodes.VALIDATION_FAILED, VALIDATION_MESSAGE, fields),
        maxFields);
  }

  /**
   * Erro sem código próprio, só com o status, e sem campos. O código vem de {@link
   * #CODES_BY_STATUS}.
   */
  static ErrorResponse forStatus(ServletRequest request, int status) {
    return of(request, new ErrorDetail(codeFor(status), messageFor(status), List.of()));
  }

  static String codeFor(int status) {
    String code = CODES_BY_STATUS.get(status);
    if (code != null) {
      return code;
    }
    return status >= 400 && status < 500 ? "bad_request" : ErrorCodes.INTERNAL_ERROR;
  }

  private static ErrorDetail cut(ErrorDetail detail, int maxFields) {
    List<FieldViolation> fields = detail.fields();
    if (fields.size() <= maxFields) {
      return detail;
    }
    return new ErrorDetail(
        detail.code(), detail.message(), fields.subList(0, maxFields), Boolean.TRUE);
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
      case 413 -> "Corpo da requisição acima do tamanho máximo.";
      case 415 -> "Tipo de conteúdo não suportado.";
      case 422 -> VALIDATION_MESSAGE;
      case 429 -> "Limite de requisições excedido.";
      case 503 -> "Serviço indisponível no momento.";
      default -> status >= 500 ? "Erro interno do servidor." : "Requisição inválida.";
    };
  }
}
