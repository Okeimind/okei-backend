package io.github.okeimind.api.contract;

import static org.assertj.core.api.Assertions.assertThat;

import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import io.github.okeimind.shared.RequestId;
import io.github.okeimind.shared.RequestIdFilter;
import io.github.okeimind.shared.UuidV7Generator;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

/**
 * O formato do {@code X-Request-Id} que o contrato declara é o mesmo que o servidor aceita. O
 * padrão vem do contrato, do parâmetro e do cabeçalho reutilizáveis, e é aplicado por um validador
 * de JSON Schema; o comportamento vem do {@link RequestId} e do {@link RequestIdFilter} reais. O
 * corpus é fixo neste teste.
 */
class RequestIdContractTest {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-11T13:15:30Z"), ZoneOffset.UTC);

  private final OpenApiContract contract = OpenApiContract.load();

  @Test
  void contractPatternAndServerAgreeOnEveryValueOfTheCorpus() {
    Map<String, Boolean> corpus = corpus();
    for (String location :
        new String[] {
          "/components/parameters/RequestId/schema", "/components/headers/RequestId/schema"
        }) {
      Schema schema = schemaAt(contract, location);
      corpus.forEach((value, accepted) -> {
        assertThat(valid(schema, value)).as(location + " [" + value + "]").isEqualTo(accepted);
        assertThat(RequestId.isAcceptable(value))
            .as("RequestId [" + value + "]")
            .isEqualTo(accepted);
        assertThat(keptByTheFilter(value))
            .as("RequestIdFilter [" + value + "]")
            .isEqualTo(accepted);
      });
    }
  }

  @Test
  void contractSaysThatAnyOtherValueIsReplacedSilently() {
    String description =
        contract.root().at("/components/parameters/RequestId/description").asString("");

    assertThat(description).contains("UUID").contains("trocado sem aviso");
  }

  @Test
  void looserPatternInTheContractIsCaught() {
    OpenApiContract bait = contract.copy();
    ((ObjectNode) bait.root().at("/components/parameters/RequestId/schema")).put("pattern", ".*");
    Schema loose = schemaAt(bait, "/components/parameters/RequestId/schema");

    assertThat(corpus().entrySet())
        .anyMatch(entry -> valid(loose, entry.getKey()) != entry.getValue());
  }

  /** Valor e se o servidor o aceita. Lista fixa: aceitos e trocados. */
  private static Map<String, Boolean> corpus() {
    Map<String, Boolean> corpus = new LinkedHashMap<>();
    corpus.put("0193b8a0-5c1e-4f6a-9b2d-3e4f5a6b7c8d", true);
    corpus.put("0193B8A0-5C1E-4F6A-9B2D-3E4F5A6B7C8D", true);
    corpus.put("6ba7b810-9dad-11d1-80b4-00c04fd430c8", true);
    corpus.put("9c5b94b1-35ad-49bb-b118-8e8fc24abf80", true);
    corpus.put("0193b8a0-5c1e-7f6a-9b2d-3e4f5a6b7c8d", true);
    corpus.put("00000000-0000-0000-0000-000000000000", true);
    corpus.put("01ARZ3NDEKTSV4RRFFQ69G5FAV", false);
    corpus.put("0193b8a05c1e4f6a9b2d3e4f5a6b7c8d", false);
    corpus.put("{0193b8a0-5c1e-4f6a-9b2d-3e4f5a6b7c8d}", false);
    corpus.put("urn:uuid:0193b8a0-5c1e-4f6a-9b2d-3e4f5a6b7c8d", false);
    corpus.put("0193b8a0-5c1e-4f6a-9b2d-3e4f5a6b7c8d ", false);
    corpus.put("0193b8a0-5c1e-4f6a-9b2d-3e4f5a6b7c8d0", false);
    corpus.put("", false);
    corpus.put("pedido 42 do integrador", false);
    corpus.put(keyLikeToken(), false);
    return corpus;
  }

  /** Valor com cara de chave de API, gerado a cada execução. */
  private static String keyLikeToken() {
    SecureRandom random = new SecureRandom();
    byte[] keyId = new byte[16];
    byte[] secret = new byte[32];
    random.nextBytes(keyId);
    random.nextBytes(secret);
    return "ak_"
        + "test_"
        + HexFormat.of().formatHex(keyId)
        + "."
        + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
  }

  private static Schema schemaAt(OpenApiContract contract, String pointer) {
    JsonNode schema = contract.root().at(pointer).deepCopy();
    return SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(schema);
  }

  private static boolean valid(Schema schema, String value) {
    return schema.validate(StringNode.valueOf(value)).isEmpty();
  }

  private static boolean keptByTheFilter(String value) {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v1/envelopes");
    request.addHeader(RequestId.HEADER, value);
    MockHttpServletResponse response = new MockHttpServletResponse();
    try {
      new RequestIdFilter(new UuidV7Generator(CLOCK))
          .doFilter(request, response, new MockFilterChain());
    } catch (Exception error) {
      throw new IllegalStateException(error);
    }
    return value.equals(response.getHeader(RequestId.HEADER));
  }
}
