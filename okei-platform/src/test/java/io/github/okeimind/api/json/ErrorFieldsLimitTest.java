package io.github.okeimind.api.json;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.api.ApiProbe;
import io.github.okeimind.api.ApiProbeController.Draft;
import io.github.okeimind.api.ApiRole;
import io.github.okeimind.api.RawHttp;
import io.github.okeimind.api.RawHttp.Body;
import io.github.okeimind.api.RawHttp.Response;
import io.github.okeimind.api.error.ApiExceptionHandler;
import io.github.okeimind.shared.TestEnvironments;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.IntFunction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.context.support.DefaultMessageSourceResolvable;
import org.springframework.core.MethodParameter;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.NestedTestConfiguration;
import org.springframework.test.context.NestedTestConfiguration.EnclosingConfiguration;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.validation.method.MethodValidationResult;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Lista {@code fields} do 422 com no máximo 20 itens, na ordem do corpo, com {@code
 * fields_truncated: true} quando cortada. Corpos com milhares de erros dentro do teto, fronteiras
 * de 1, 20 e 21, o corpo de 51 MB com 4 milhões de campos desconhecidos (com o teto de corpo
 * levantado só nesse contexto) e o montador com as exceções de validação de parâmetro e de Bean
 * Validation.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {TestEnvironments.OUTSIDE_LOCAL_MODE, TestEnvironments.LOOPBACK_ONLY})
@Import(ApiProbe.class)
@ApiRole
class ErrorFieldsLimitTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String DRAFTS = "/v1/test/probe/drafts";
  private static final int MAX = 20;

  @LocalServerPort private int port;

  private RawHttp http;

  @BeforeEach
  void setUp() {
    http = new RawHttp(port);
    ApiProbe.reset();
  }

  // (a) Milhares de erros dentro do teto

  @Test
  void fiveThousandUnknownFieldsAtTheRootGiveTheFirstTwenty() {
    JsonNode error = refused(object(5_000, index -> "\"u%04d\": 0".formatted(index)));

    assertFields(error, index -> "u%04d:unknown_field".formatted(index));
    assertThat(error.get("fields_truncated").asBoolean()).isTrue();
  }

  @Test
  void fiveThousandUnknownFieldsNestedAndInAListGiveTheFirstTwenty() {
    JsonNode nested =
        refused("{\"nested\": " + object(5_000, index -> "\"u%04d\": 0".formatted(index)) + "}");
    JsonNode inList =
        refused("{\"items\": " + list(5_000, index -> "{\"u%04d\": 0}".formatted(index)) + "}");

    assertFields(nested, index -> "nested.u%04d:unknown_field".formatted(index));
    assertFields(inList, index -> "items[%d].u%04d:unknown_field".formatted(index, index));
    assertThat(nested.get("fields_truncated").asBoolean()).isTrue();
    assertThat(inList.get("fields_truncated").asBoolean()).isTrue();
  }

  @Test
  void fiveThousandRepeatedNamesGiveTheFirstTwenty() {
    JsonNode error = refused(object(5_000, index -> "\"name\": \"a\""));

    assertFields(error, index -> "name:duplicate_field");
    assertThat(error.get("fields_truncated").asBoolean()).isTrue();
  }

  @Test
  void listOfFiveThousandValuesOfTheWrongTypeGivesTheFirstTwenty() {
    JsonNode error = refused("{\"list\": " + list(5_000, index -> "\"x\"") + "}");

    assertFields(error, index -> "list[%d]:invalid_format".formatted(index));
    assertThat(error.get("fields_truncated").asBoolean()).isTrue();
  }

  @Test
  void mixedErrorsComeInTheOrderOfTheBody() {
    JsonNode error =
        refused(
            "{\"a\": 1, \"count\": \"x\", \"name\": \"n\", \"name\": \"n\","
                + " \"list\": [1, \"x\"], \"nested\": {\"b\": 2}}");

    assertThat(fields(error))
        .containsExactly(
            "a:unknown_field",
            "count:invalid_format",
            "name:duplicate_field",
            "list[1]:invalid_format",
            "nested.b:unknown_field");
  }

  // (b) Fronteira

  @Test
  void oneAndTwentyErrorsAreNotTruncatedAndTwentyOneAre() {
    JsonNode one = refused(object(1, index -> "\"u%04d\": 0".formatted(index)));
    JsonNode twenty = refused(object(MAX, index -> "\"u%04d\": 0".formatted(index)));
    JsonNode twentyOne = refused(object(MAX + 1, index -> "\"u%04d\": 0".formatted(index)));

    assertThat(one.get("fields")).hasSize(1);
    assertThat(one.has("fields_truncated")).isFalse();
    assertThat(twenty.get("fields")).hasSize(MAX);
    assertThat(twenty.has("fields_truncated")).isFalse();
    assertFields(twentyOne, index -> "u%04d:unknown_field".formatted(index));
    assertThat(twentyOne.get("fields_truncated").asBoolean()).isTrue();
  }

  // (c) O coletor e o parser param no 21º

  @Test
  void theCollectorKeepsAtMostTwentyOneNamesAndStopsReading() {
    StrictJson strict = StrictJson.of(JsonMapper.builder().build(), Long.MAX_VALUE, MAX);
    CountingInput body = new CountingInput(new GateBody(4_000_000));

    assertThatThrownBy(() -> strict.read(JSON.getTypeFactory().constructType(Draft.class), body))
        .isInstanceOfSatisfying(
            BodyFieldsException.class,
            refused -> {
              assertThat(refused.fields()).hasSize(MAX + 1);
              assertThat(refused.fields().getLast().path()).isEqualTo(GateBody.name(MAX));
            });
    assertThat(body.read).isLessThan(1 << 20);
  }

  // (d) Nenhum outro status ganha fields_truncated

  @Test
  void otherStatusesNeverCarryFieldsTruncated() {
    byte[] large = object(MAX + 1, index -> "\"u%04d\": 0".formatted(index)).getBytes();
    List<Response> responses =
        List.of(
            http.exchange(head("POST", DRAFTS, null, large.length), Body.of(large)),
            http.exchange(head("POST", DRAFTS, ApiProbe.VALID, 300_000), Body.none()),
            http.exchange(head("GET", "/v1/test/probe/missing", ApiProbe.VALID, 0), Body.none()),
            http.exchange(head("POST", DRAFTS, ApiProbe.VALID, 3), Body.of("{x}".getBytes())),
            http.exchange(head("GET", "/v1/test/probe/boom", ApiProbe.VALID, 0), Body.none()));

    assertThat(responses).extracting(Response::status).containsExactly(401, 413, 404, 400, 500);
    for (Response response : responses) {
      assertThat(response.json().get("error").has("fields_truncated")).isFalse();
      assertThat(response.json().get("error").get("fields")).isEmpty();
    }
  }

  // Montador: validação de parâmetro e Bean Validation

  @Test
  void methodArgumentNotValidWithFiveThousandErrorsIsCut() throws Exception {
    BeanPropertyBindingResult result = new BeanPropertyBindingResult(new Object(), "draft");
    for (int index = 0; index < 5_000; index++) {
      result.addError(
          new FieldError("draft", "f" + index, null, false, new String[] {"NotNull"}, null, "x"));
    }
    MethodParameter parameter =
        new MethodParameter(Endpoint.class.getDeclaredMethod("create", Object.class), 0);

    JsonNode error = handled(new MethodArgumentNotValidException(parameter, result)).get("error");

    assertFields(error, index -> "f%d:required".formatted(index));
    assertThat(error.get("fields_truncated").asBoolean()).isTrue();
  }

  /** Os 5.000 erros se dividem por 25 parâmetros, porque sai um item por parâmetro. */
  @Test
  void handlerMethodValidationWithFiveThousandErrorsIsCut() throws Exception {
    Method method =
        Arrays.stream(Endpoint.class.getDeclaredMethods())
            .filter(candidate -> candidate.getName().equals("list"))
            .findFirst()
            .orElseThrow();
    int parameters = method.getParameterCount();
    List<ParameterValidationResult> results = new ArrayList<>();
    for (int parameter = 0; parameter < parameters; parameter++) {
      results.add(tooLarge(new MethodParameter(method, parameter), 5_000 / parameters));
    }

    JsonNode error =
        handled(
                new HandlerMethodValidationException(
                    MethodValidationResult.create(new Endpoint(), method, results)))
            .get("error");

    assertThat(parameters).isEqualTo(25);
    assertFields(error, index -> "p%02d:out_of_range".formatted(index));
    assertThat(error.get("fields_truncated").asBoolean()).isTrue();
  }

  /** Os 5.000 erros de um parâmetro só são um item, e a lista não é cortada. */
  @Test
  void fiveThousandErrorsOfTheSameParameterAreOneItem() throws Exception {
    Method method = Endpoint.class.getDeclaredMethod("single", int.class);

    JsonNode error =
        handled(
                new HandlerMethodValidationException(
                    MethodValidationResult.create(
                        new Endpoint(),
                        method,
                        List.of(tooLarge(new MethodParameter(method, 0), 5_000)))))
            .get("error");

    assertThat(error.get("fields").valueStream())
        .extracting(item -> item.get("field").asString() + ":" + item.get("reason").asString())
        .containsExactly("limit:out_of_range");
    assertThat(error.has("fields_truncated")).isFalse();
  }

  private static ParameterValidationResult tooLarge(MethodParameter parameter, int count) {
    List<DefaultMessageSourceResolvable> errors = new ArrayList<>();
    for (int index = 0; index < count; index++) {
      errors.add(new DefaultMessageSourceResolvable(new String[] {"Max"}, "max"));
    }
    return new ParameterValidationResult(
        parameter, 500, errors, null, null, null, (error, type) -> error);
  }

  /** O corpo do gate, com o teto de corpo levantado só neste contexto. */
  @Nested
  @NestedTestConfiguration(EnclosingConfiguration.OVERRIDE)
  @ApiRole
  @SpringBootTest(
      webEnvironment = WebEnvironment.RANDOM_PORT,
      properties = {
        TestEnvironments.OUTSIDE_LOCAL_MODE,
        TestEnvironments.LOOPBACK_ONLY,
        "okei.api.max-request-body=64MB"
      })
  @Import(ApiProbe.class)
  class GateBodyWithTheLimitRaised {

    @LocalServerPort private int port;

    @Test
    void fourMillionUnknownFieldsAnswerTwentyItemsAfterReadingLessThanOneMebibyte() {
      RawHttp raw = new RawHttp(port);
      GateBody gate = new GateBody(4_000_000);
      byte[] small = GateBody.text(MAX + 1).getBytes(StandardCharsets.UTF_8);
      Response reference =
          raw.exchange(head("POST", DRAFTS, ApiProbe.VALID, small.length), Body.of(small));

      ApiProbe.reset();
      List<MemoryPoolMXBean> heap = heapPools();
      System.gc();
      heap.forEach(MemoryPoolMXBean::resetPeakUsage);
      long start = System.nanoTime();
      Response response =
          raw.exchange(head("POST", DRAFTS, ApiProbe.VALID, gate.length()), gate::writeTo);
      long millis = (System.nanoTime() - start) / 1_000_000;
      long peak = heap.stream().mapToLong(pool -> pool.getPeakUsage().getUsed()).sum();
      long read = ApiProbe.BYTES_READ.get();
      System.out.printf(
          "ErrorFieldsLimitTest: gate body of %d bytes answered %d in %d ms, %d bytes of the body"
              + " read, peak heap %d MiB, response of %d bytes%n",
          gate.length(), response.status(), millis, read, peak >> 20, response.body().length());

      assertThat(response.status()).isEqualTo(422);
      JsonNode error = response.json().get("error");
      assertFields(error, GateBody::name, "unknown_field");
      assertThat(error.get("fields_truncated").asBoolean()).isTrue();
      assertThat(read).isLessThan(1 << 20);
      assertThat(response.bodyWithoutRequestId()).isEqualTo(reference.bodyWithoutRequestId());
    }
  }

  // Apoio

  private JsonNode refused(String body) {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    Response response =
        http.exchange(head("POST", DRAFTS, ApiProbe.VALID, bytes.length), Body.of(bytes));
    assertThat(bytes.length).isLessThanOrEqualTo(262_144);
    assertThat(response.status()).as(response.body()).isEqualTo(422);
    assertThat(ApiProbe.RECEIVED.get()).isNull();
    JsonNode error = response.json().get("error");
    assertThat(error.get("code").asString()).isEqualTo("validation_failed");
    return error;
  }

  private static void assertFields(JsonNode error, IntFunction<String> expected) {
    List<String> wanted = new ArrayList<>();
    for (int index = 0; index < MAX; index++) {
      wanted.add(expected.apply(index));
    }
    assertThat(fields(error)).containsExactlyElementsOf(wanted);
  }

  private static void assertFields(JsonNode error, IntFunction<String> name, String reason) {
    assertFields(error, index -> name.apply(index) + ":" + reason);
  }

  private static List<String> fields(JsonNode error) {
    List<String> fields = new ArrayList<>();
    error
        .get("fields")
        .forEach(field ->
            fields.add(field.get("field").asString() + ":" + field.get("reason").asString()));
    return fields;
  }

  private static JsonNode handled(Exception exception) throws Exception {
    ResponseEntity<Object> response =
        new ApiExceptionHandler()
            .handleException(exception, new ServletWebRequest(new MockHttpServletRequest()));
    assertThat(response).isNotNull();
    assertThat(response.getStatusCode().value()).isEqualTo(422);
    return JSON.valueToTree(response.getBody());
  }

  private static String object(int count, IntFunction<String> member) {
    StringBuilder body = new StringBuilder("{");
    for (int index = 0; index < count; index++) {
      body.append(index == 0 ? "" : ", ").append(member.apply(index));
    }
    return body.append('}').toString();
  }

  private static String list(int count, IntFunction<String> item) {
    StringBuilder body = new StringBuilder("[");
    for (int index = 0; index < count; index++) {
      body.append(index == 0 ? "" : ", ").append(item.apply(index));
    }
    return body.append(']').toString();
  }

  private static List<MemoryPoolMXBean> heapPools() {
    return ManagementFactory.getMemoryPoolMXBeans().stream()
        .filter(pool -> pool.getType() == MemoryType.HEAP)
        .toList();
  }

  private static String head(String method, String path, String authorization, long length) {
    return method
        + " "
        + path
        + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json"
        + (authorization == null ? "" : "\r\nAuthorization: " + authorization)
        + "\r\nContent-Length: "
        + length;
  }

  /** Métodos só para montar as exceções de validação. */
  static final class Endpoint {
    void create(Object draft) {}

    void single(int limit) {}

    void list(
        int p00,
        int p01,
        int p02,
        int p03,
        int p04,
        int p05,
        int p06,
        int p07,
        int p08,
        int p09,
        int p10,
        int p11,
        int p12,
        int p13,
        int p14,
        int p15,
        int p16,
        int p17,
        int p18,
        int p19,
        int p20,
        int p21,
        int p22,
        int p23,
        int p24) {}
  }

  /**
   * O corpo do gate: um objeto com {@code count} campos desconhecidos de nome de largura fixa,
   * gerado em fluxo, com cerca de 13 bytes por campo.
   */
  static final class GateBody extends InputStream {

    private final int count;
    private int next;
    private byte[] pending = "{".getBytes(StandardCharsets.US_ASCII);
    private int position;
    private boolean closed;

    GateBody(int count) {
      this.count = count;
    }

    static String name(int index) {
      return "f%07d".formatted(index);
    }

    static String text(int count) {
      StringBuilder text = new StringBuilder("{");
      for (int index = 0; index < count; index++) {
        text.append(index == 0 ? "" : ",").append('"').append(name(index)).append("\":0");
      }
      return text.append('}').toString();
    }

    long length() {
      return 2L + (long) count * 13 - 1;
    }

    void writeTo(OutputStream out) throws IOException {
      byte[] buffer = new byte[65_536];
      int read;
      while ((read = read(buffer, 0, buffer.length)) > 0) {
        out.write(buffer, 0, read);
      }
    }

    @Override
    public int read() {
      if (position == pending.length && !refill()) {
        return -1;
      }
      return pending[position++];
    }

    @Override
    public int read(byte[] buffer, int offset, int length) {
      int written = 0;
      while (written < length) {
        if (position == pending.length && !refill()) {
          break;
        }
        int size = Math.min(length - written, pending.length - position);
        System.arraycopy(pending, position, buffer, offset + written, size);
        position += size;
        written += size;
      }
      return written == 0 ? -1 : written;
    }

    private boolean refill() {
      if (closed) {
        return false;
      }
      String piece;
      if (next < count) {
        piece = (next == 0 ? "" : ",") + "\"" + name(next) + "\":0";
        next++;
      } else {
        piece = "}";
        closed = true;
      }
      pending = piece.getBytes(StandardCharsets.US_ASCII);
      position = 0;
      return true;
    }
  }

  /** Conta os bytes lidos de outro fluxo. */
  static final class CountingInput extends InputStream {

    private final InputStream source;
    private long read;

    CountingInput(InputStream source) {
      this.source = source;
    }

    @Override
    public int read() throws IOException {
      int value = source.read();
      if (value >= 0) {
        read++;
      }
      return value;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
      int count = source.read(buffer, offset, length);
      if (count > 0) {
        read += count;
      }
      return count;
    }
  }
}
