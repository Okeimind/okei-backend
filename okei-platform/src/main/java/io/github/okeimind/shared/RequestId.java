package io.github.okeimind.shared;

import jakarta.servlet.ServletRequest;
import java.util.Optional;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Identificador da requisição: cabeçalho {@code X-Request-Id}, chave {@code request_id} no MDC e
 * atributo da requisição gravado pelo {@link RequestIdFilter}.
 *
 * <p>Um valor recebido do cliente só é aceito no formato textual de UUID ({@code 8-4-4-4-12} em
 * hexadecimal, qualquer versão). Fora disso o filtro gera um novo. O formato impede quebra de linha
 * e outros caracteres de controle nos logs, e um token, segredo ou código de uso único usado como
 * id de correlação não chega ao campo {@code request_id} do log.
 */
public final class RequestId {

  public static final String HEADER = "X-Request-Id";
  public static final String MDC_KEY = "request_id";
  public static final String ATTRIBUTE = RequestId.class.getName();

  private static final Pattern ACCEPTED =
      Pattern.compile(
          "[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}");

  private RequestId() {}

  /** Diz se o valor recebido do cliente pode ser usado como request id. */
  public static boolean isAcceptable(@Nullable String value) {
    return value != null && ACCEPTED.matcher(value).matches();
  }

  /** Request id da requisição, gravado pelo {@link RequestIdFilter}. */
  public static Optional<String> of(ServletRequest request) {
    return request.getAttribute(ATTRIBUTE) instanceof String id
        ? Optional.of(id)
        : Optional.empty();
  }
}
