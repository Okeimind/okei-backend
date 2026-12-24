package io.github.okeimind.api.limits;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.json.JsonMapper;

/**
 * O {@link RequestBodyLimitFilter} com uma lista de teste de operações binárias, porque a de
 * produção é vazia. O teto com a lista de produção, pelo servidor real, está no {@link
 * RequestBodyLimitTest}.
 */
class RequestBodyLimitFilterTest {

  private static final String JSON = "application/json";
  private static final int LIMIT = 1_024;
  private static final List<String> PDF = List.of("application/pdf");
  private static final String CONTENT = "/v1/test/binary/7/content";

  private final RequestBodyLimitFilter filter =
      new RequestBodyLimitFilter(
          LIMIT,
          JsonMapper.builder().build(),
          new BinaryUploads(
              List.of(
                  new BinaryUpload(
                      "POST", "/v1/test/binary/{id}/content", DataSize.ofMegabytes(1), PDF))));

  // Operação binária fora do teto

  @Test
  void listedOperationIsOutsideTheGeneralLimit() throws Exception {
    assertThat(statusOf("POST", CONTENT, "application/pdf")).isEqualTo(200);
  }

  /** A isenção é do método e do caminho juntos. */
  @Test
  void otherMethodOrOtherPathStaysUnderTheLimit() throws Exception {
    assertThat(statusOf("PUT", CONTENT, JSON)).isEqualTo(413);
    assertThat(statusOf("PATCH", CONTENT, JSON)).isEqualTo(413);
    assertThat(statusOf("POST", CONTENT + "/other", JSON)).isEqualTo(413);
    assertThat(statusOf("POST", "/v1/test/binary/7", JSON)).isEqualTo(413);
  }

  /** Na operação da lista valem só os tipos dela, e fora dela só o JSON. */
  @Test
  void listedOperationTakesOnlyItsOwnTypes() throws Exception {
    assertThat(statusOf("POST", CONTENT, "Application/PDF")).isEqualTo(200);
    assertThat(statusOf("POST", CONTENT, JSON)).isEqualTo(415);
    assertThat(statusOf("POST", CONTENT, "application/pdf; version=1")).isEqualTo(415);
    assertThat(statusOf("POST", CONTENT, "image/png")).isEqualTo(415);
    assertThat(statusOf("PUT", CONTENT, "application/pdf")).isEqualTo(415);
    assertThat(statusOf("POST", "/v1/test/binary/7", "application/pdf")).isEqualTo(415);
  }

  /** Status da requisição com um byte além do teto; 200 é o da cadeia, que recebeu a requisição. */
  private int statusOf(String method, String path, String type) throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest(method, path);
    request.setContentType(type);
    request.setContent(new byte[LIMIT + 1]);
    MockHttpServletResponse response = new MockHttpServletResponse();
    MockFilterChain chain = new MockFilterChain();
    filter.doFilter(request, response, chain);
    assertThat(chain.getRequest() != null).isEqualTo(response.getStatus() == 200);
    return response.getStatus();
  }
}
