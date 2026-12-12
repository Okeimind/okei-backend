package io.github.okeimind.shared;

import jakarta.servlet.ServletRequest;
import java.util.Optional;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Identificador da requisição: cabeçalho {@code X-Request-Id}, chave {@code request_id} no MDC e
 * atributo da requisição gravado pelo {@link RequestIdFilter}.
 *
 * <p>Um valor recebido do cliente só é aceito com 1 a 64 caracteres de {@code [A-Za-z0-9._-]}. Fora
 * disso o filtro gera um novo, o que impede quebra de linha e outros caracteres de controle nos
 * logs.
 */
public final class RequestId {

  public static final String HEADER = "X-Request-Id";
  public static final String MDC_KEY = "request_id";
  public static final String ATTRIBUTE = RequestId.class.getName();
  public static final int MAX_LENGTH = 64;

  private static final Pattern ACCEPTED = Pattern.compile("[A-Za-z0-9._-]{1," + MAX_LENGTH + "}");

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
