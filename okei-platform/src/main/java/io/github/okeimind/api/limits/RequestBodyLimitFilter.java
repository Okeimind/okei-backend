package io.github.okeimind.api.limits;

import io.github.okeimind.api.error.AccessErrorResponses;
import io.github.okeimind.shared.ErrorResponse;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tipo e teto do corpo de toda a {@code /v1}, logo depois do filtro de request id e antes da
 * admissão e da autenticação. Primeiro o tipo, só pelos cabeçalhos e sem ler nada do corpo:
 *
 * <ul>
 *   <li>Sem corpo, o {@code Content-Type} não é conferido. O que conta como corpo está em {@link
 *       RequestBodies#isPresent}.
 *   <li>Corpo em {@code GET}, {@code HEAD} ou {@code DELETE}: 400 {@code bad_request}.
 *   <li>Corpo nos outros métodos: só {@code application/json}, sem parâmetro ou com {@code
 *       charset=utf-8}, e nas operações da lista {@link BinaryUploads} só um dos tipos dela. O
 *       resto é 415 {@code unsupported_media_type}. Assim o servidor nunca monta parâmetro de
 *       formulário nem parte de multipart, seja qual for o código do controller.
 * </ul>
 *
 * <p>Depois o teto:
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
 * passa pelo log. Ela fecha a conexão, porque o corpo que ficou sem ler seria tomado pela
 * requisição seguinte. Ficam fora do teto só as operações de envio binário.
 */
public final class RequestBodyLimitFilter extends HttpFilter {

  private static final long serialVersionUID = 1L;

  /**
   * Operações de envio binário de produção, fora deste teto. Vazia: o contrato ainda não tem envio
   * binário. A aplicação a lê pelo bean {@link BinaryUploads}.
   */
  public static final List<BinaryUpload> BINARY_UPLOADS = List.of();

  private static final Set<String> METHODS_WITHOUT_BODY = Set.of("GET", "HEAD", "DELETE");

  /** O valor inteiro do cabeçalho: qualquer outro parâmetro, e outro charset, é recusado. */
  private static final Pattern JSON_TYPE =
      Pattern.compile(
          "application/json(?:[ \\t]*;[ \\t]*charset=(?:utf-8|\"utf-8\"))?",
          Pattern.CASE_INSENSITIVE);

  private final long maxBytes;
  private final transient JsonMapper json;
  private final transient BinaryUploads binaryUploads;
  private final transient List<Exclusion> exclusions;

  RequestBodyLimitFilter(long maxBytes, JsonMapper json, BinaryUploads binaryUploads) {
    if (maxBytes < 1) {
      throw new IllegalArgumentException("maxBytes must be positive");
    }
    this.maxBytes = maxBytes;
    this.json = json;
    this.binaryUploads = binaryUploads;
    this.exclusions = binaryUploads.operations().stream().map(Exclusion::of).toList();
  }

  /** Teto em bytes. */
  public long maxBytes() {
    return maxBytes;
  }

  /** Operações fora do teto, a mesma lista da conferência das rotas. */
  public BinaryUploads binaryUploads() {
    return binaryUploads;
  }

  @Override
  protected void doFilter(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws IOException, ServletException {
    Optional<Exclusion> upload = uploadOf(request);
    if (RequestBodies.isPresent(request)) {
      if (METHODS_WITHOUT_BODY.contains(request.getMethod())) {
        refuse(AccessErrorResponses.rejected(request), response);
        return;
      }
      if (!acceptsTheType(request, upload)) {
        refuse(AccessErrorResponses.unsupportedMediaType(request), response);
        return;
      }
    }
    if (upload.isPresent()) {
      chain.doFilter(request, response);
      return;
    }
    long declared = request.getContentLengthLong();
    if (declared > maxBytes) {
      refuse(AccessErrorResponses.payloadTooLarge(request), response);
      return;
    }
    if (declared >= 0) {
      chain.doFilter(request, response);
      return;
    }
    byte[] body = BufferedBodyRequest.readUpTo(request.getInputStream(), maxBytes);
    if (body.length > maxBytes) {
      refuse(AccessErrorResponses.payloadTooLarge(request), response);
      return;
    }
    chain.doFilter(new BufferedBodyRequest(request, body), response);
  }

  private void refuse(ResponseEntity<ErrorResponse> refusal, HttpServletResponse response)
      throws IOException {
    response.setHeader(HttpHeaders.CONNECTION, "close");
    AccessErrorResponses.write(refusal, response, json);
  }

  /** Um só {@code Content-Type}, com um valor que a operação aceita. */
  private static boolean acceptsTheType(HttpServletRequest request, Optional<Exclusion> upload) {
    List<String> declared = Collections.list(request.getHeaders(HttpHeaders.CONTENT_TYPE));
    if (declared.size() != 1) {
      return false;
    }
    String type = declared.getFirst().strip();
    return upload
        .map(operation -> operation.contentTypes().stream().anyMatch(type::equalsIgnoreCase))
        .orElseGet(() -> JSON_TYPE.matcher(type).matches());
  }

  /** A operação binária da requisição; vazio para as outras. */
  private Optional<Exclusion> uploadOf(HttpServletRequest request) {
    if (exclusions.isEmpty()) {
      return Optional.empty();
    }
    PathContainer path = PathContainer.parsePath(request.getRequestURI());
    return exclusions.stream()
        .filter(exclusion -> exclusion.matches(request.getMethod(), path))
        .findFirst();
  }

  private record Exclusion(String method, PathPattern path, List<String> contentTypes) {

    static Exclusion of(BinaryUpload upload) {
      return new Exclusion(
          upload.method(),
          PathPatternParser.defaultInstance.parse(upload.path()),
          upload.contentTypes());
    }

    boolean matches(String requestMethod, PathContainer requestPath) {
      return method.equals(requestMethod) && path.matches(requestPath);
    }
  }
}
