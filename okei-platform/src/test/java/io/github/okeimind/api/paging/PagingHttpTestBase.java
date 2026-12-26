package io.github.okeimind.api.paging;

import io.github.okeimind.api.ApiRole;
import io.github.okeimind.api.HmacKeys;
import io.github.okeimind.api.RawHttp;
import io.github.okeimind.api.paging.PagingTestConfiguration.Caller;
import io.github.okeimind.shared.TestEnvironments;
import java.util.Arrays;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Base dos testes da paginação pelo servidor real: porta livre, cadeia de segurança de produção,
 * listagens de {@link PagingTestController} e a chave do cursor gerada nesta execução. A requisição
 * vai por soquete cru, com a query string exatamente como o teste a escreve.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, TestEnvironments.LOOPBACK_ONLY})
@Import(PagingTestConfiguration.class)
@ApiRole
abstract class PagingHttpTestBase {

  static final String CURSOR_KEY = TestCursorKeys.generated();

  static final JsonMapper JSON = JsonMapper.builder().build();

  @LocalServerPort int port;

  @Autowired MemoryRows rows;

  @DynamicPropertySource
  static void cursorKey(DynamicPropertyRegistry registry) {
    registry.add(HmacKeys.CURSOR_KEY, () -> CURSOR_KEY);
  }

  /** {@code GET} com a linha de requisição crua. */
  RawHttp.Response get(Caller caller, String target) {
    return new RawHttp(port)
        .exchange(
            "GET "
                + target
                + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: "
                + caller.authorization
                + "\r\nConnection: close",
            RawHttp.Body.none());
  }

  static JsonNode json(RawHttp.Response response) {
    return JSON.readTree(response.body());
  }

  /** Corpo com o request id trocado por um marcador, para comparar byte a byte. */
  static String bodyWithoutRequestId(RawHttp.Response response) {
    String requestId = response.headers().getOrDefault("x-request-id", "");
    return requestId.isEmpty() ? response.body() : response.body().replace(requestId, "<id>");
  }

  /** Linha de status e cabeçalhos, sem {@code X-Request-Id} e sem {@code Date}. */
  static String headWithoutRequestId(RawHttp.Response response) {
    return Arrays.stream(response.head().split("\r\n"))
        .filter(line -> !line.regionMatches(true, 0, "X-Request-Id:", 0, 13))
        .filter(line -> !line.regionMatches(true, 0, "Date:", 0, 5))
        .collect(Collectors.joining("\r\n"));
  }
}
