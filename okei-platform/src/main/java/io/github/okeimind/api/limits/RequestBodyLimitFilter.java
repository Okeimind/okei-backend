package io.github.okeimind.api.limits;

import io.github.okeimind.api.error.AccessErrorResponses;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import tools.jackson.databind.json.JsonMapper;

/**
 * Teto de corpo de toda a {@code /v1}, logo depois do filtro de request id e antes da autenticação.
 *
 * <ul>
 *   <li>{@code Content-Length} acima do teto: 413 {@code payload_too_large} sem ler nenhum byte do
 *       corpo.
 *   <li>Sem {@code Content-Length} (corpo em pedaços): o filtro lê o corpo em pedaços de 8 KiB,
 *       contando, e para no primeiro pedaço que passa do teto, com o mesmo 413. Dentro do teto, o
 *       corpo lido segue na requisição. A leitura acontece antes da autenticação, para o 413 não
 *       depender da credencial.
 *   <li>{@code Content-Length} dentro do teto: a requisição segue como veio; o Tomcat não entrega
 *       mais bytes do que o declarado.
 * </ul>
 *
 * <p>A resposta não depende da credencial, não traz nada da requisição além do request id e não
 * passa pelo log. Ficam fora só as operações de {@link #BINARY_UPLOADS}, de envio binário, que têm
 * teto próprio.
 */
public final class RequestBodyLimitFilter extends HttpFilter {

  private static final long serialVersionUID = 1L;

  /**
   * Operações de envio binário, fora deste teto, como {@code POST /v1/caminho/{id}}. Vazia: o
   * contrato ainda não tem envio binário.
   */
  public static final List<String> BINARY_UPLOADS = List.of();

  private final long maxBytes;
  private final transient JsonMapper json;
  private final transient List<Exclusion> exclusions;

  public RequestBodyLimitFilter(long maxBytes, JsonMapper json) {
    this(maxBytes, json, BINARY_UPLOADS);
  }

  RequestBodyLimitFilter(long maxBytes, JsonMapper json, List<String> binaryUploads) {
    if (maxBytes < 1) {
      throw new IllegalArgumentException("maxBytes must be positive");
    }
    this.maxBytes = maxBytes;
    this.json = json;
    this.exclusions = binaryUploads.stream().map(Exclusion::parse).toList();
  }

  /** Teto em bytes. */
  public long maxBytes() {
    return maxBytes;
  }

  @Override
  protected void doFilter(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws IOException, ServletException {
    if (excluded(request)) {
      chain.doFilter(request, response);
      return;
    }
    long declared = request.getContentLengthLong();
    if (declared > maxBytes) {
      refuse(request, response);
      return;
    }
    if (declared >= 0) {
      chain.doFilter(request, response);
      return;
    }
    byte[] body = BufferedBodyRequest.readUpTo(request.getInputStream(), maxBytes);
    if (body.length > maxBytes) {
      refuse(request, response);
      return;
    }
    chain.doFilter(new BufferedBodyRequest(request, body), response);
  }

  private void refuse(HttpServletRequest request, HttpServletResponse response) throws IOException {
    AccessErrorResponses.write(AccessErrorResponses.payloadTooLarge(request), response, json);
  }

  private boolean excluded(HttpServletRequest request) {
    if (exclusions.isEmpty()) {
      return false;
    }
    PathContainer path = PathContainer.parsePath(request.getRequestURI());
    return exclusions.stream().anyMatch(exclusion -> exclusion.matches(request.getMethod(), path));
  }

  private record Exclusion(String method, PathPattern path) {

    static Exclusion parse(String operation) {
      String[] parts = operation.split(" ", 2);
      if (parts.length != 2) {
        throw new IllegalArgumentException("operation must be METHOD /path: " + operation);
      }
      return new Exclusion(parts[0], PathPatternParser.defaultInstance.parse(parts[1]));
    }

    boolean matches(String requestMethod, PathContainer requestPath) {
      return method.equals(requestMethod) && path.matches(requestPath);
    }
  }
}
