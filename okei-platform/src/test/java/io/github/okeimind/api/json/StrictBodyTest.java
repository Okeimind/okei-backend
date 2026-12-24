package io.github.okeimind.api.json;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;

import io.github.okeimind.TestRoutesSecurity;
import io.github.okeimind.api.json.StrictBodyTestController.Draft;
import io.github.okeimind.ops.JobPayload;
import io.github.okeimind.shared.RequestIdFilter;
import io.github.okeimind.shared.TestEnvironments;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Corpo estrito pela aplicação real: o {@code MockMvc} sobe com o contexto, os conversores de
 * mensagens de produção, a cadeia de segurança e o filtro de request id. Campo desconhecido, campo
 * que o servidor define, nome repetido, caixa diferente e tipo errado são recusados com 422, sem
 * eco do valor e sem chegar ao método.
 */
@SpringBootTest(properties = TestEnvironments.OUTSIDE_LOCAL_MODE)
@Import({StrictBodyTestController.class, TestRoutesSecurity.class})
class StrictBodyTest {

  private static final String PATH = "/test/strict-body/drafts";
  private static final JsonMapper READER = JsonMapper.builder().build();

  @Autowired private WebApplicationContext context;
  @Autowired private FilterRegistrationBean<RequestIdFilter> requestIdFilter;
  @Autowired private JsonMapper applicationMapper;

  private MockMvc mvc;
  private String canary;

  @BeforeEach
  void setUp() {
    mvc =
        MockMvcBuilders.webAppContextSetup(context)
            .addFilters(requestIdFilter.getFilter())
            .apply(springSecurity())
            .build();
    StrictBodyTestController.RECEIVED.set(null);
    StrictBodyTestController.NUMBERS.set(null);
    canary = "canario-" + UUID.randomUUID();
  }

  @Test
  void validBodyReachesTheMethod() throws Exception {
    MockHttpServletResponse response =
        post(
            """
            {"name": "a", "count": 2, "active": true, "nested": {"label": "b"},
             "items": [{"label": "c"}]}
            """);

    assertThat(response.getStatus()).isEqualTo(200);
    assertThat(StrictBodyTestController.RECEIVED.get())
        .isEqualTo(
            new Draft(
                "a",
                2,
                true,
                new StrictBodyTestController.Nested("b"),
                List.of(new StrictBodyTestController.Item("c"))));
  }

  @Test
  void unknownFieldAtTheRootIsRefusedWithoutEchoingTheValue() throws Exception {
    MockHttpServletResponse response = post("{\"name\": \"a\", \"extra\": \"" + canary + "\"}");

    assertRefused(response, List.of("extra:unknown_field"));
  }

  @Test
  void unknownFieldInANestedObjectIsNamedWithItsPath() throws Exception {
    MockHttpServletResponse response =
        post("{\"nested\": {\"label\": \"b\", \"extra\": {\"deep\": \"" + canary + "\"}}}");

    assertRefused(response, List.of("nested.extra:unknown_field"));
  }

  @Test
  void unknownFieldInsideAListIsNamedWithTheIndex() throws Exception {
    MockHttpServletResponse response =
        post(
            "{\"items\": [{\"label\": \"c\"}, {\"label\": \"d\", \"extra\": [\""
                + canary
                + "\"]}]}");

    assertRefused(response, List.of("items[1].extra:unknown_field"));
  }

  @Test
  void everyUnknownFieldHasItsOwnItem() throws Exception {
    MockHttpServletResponse response =
        post(
            """
            {"first": 1, "name": "a", "nested": {"second": "%s"},
             "items": [{"third": true}], "fourth": null}
            """
                .formatted(canary));

    assertRefused(
        response,
        List.of(
            "first:unknown_field",
            "nested.second:unknown_field",
            "items[0].third:unknown_field",
            "fourth:unknown_field"));
  }

  @Test
  void fieldsThatTheServerDefinesAreUnknownAndNeverReachTheObject() throws Exception {
    MockHttpServletResponse response =
        post(
            """
            {"name": "a", "id": "%1$s", "organization_id": "%1$s", "account_id": "%1$s",
             "environment": "production", "status": "completed", "created_at": "%1$s"}
            """
                .formatted(canary));

    assertRefused(
        response,
        List.of(
            "id:unknown_field",
            "organization_id:unknown_field",
            "account_id:unknown_field",
            "environment:unknown_field",
            "status:unknown_field",
            "created_at:unknown_field"));
  }

  @Test
  void repeatedNameInTheSameObjectIsRefused() throws Exception {
    MockHttpServletResponse response = post("{\"name\": \"a\", \"name\": \"" + canary + "\"}");

    assertRefused(response, List.of("name:duplicate_field"));
  }

  @Test
  void repeatedNameInANestedObjectIsRefusedWithItsPath() throws Exception {
    MockHttpServletResponse response =
        post("{\"items\": [{\"label\": \"a\", \"label\": \"" + canary + "\"}]}");

    assertRefused(response, List.of("items[0].label:duplicate_field"));
  }

  @Test
  void nameWithAnotherCaseIsAnUnknownField() throws Exception {
    MockHttpServletResponse response = post("{\"Name\": \"" + canary + "\"}");

    assertRefused(response, List.of("Name:unknown_field"));
  }

  @Test
  void unknownNameOutsideTheAlphabetOrTooLongIsNotEchoed() throws Exception {
    String tooLong = "a".repeat(65);
    MockHttpServletResponse response =
        post(
            "{\"%s\": 1, \"bad name\": 2, \"<script>\": 3, \"nomeé\": 4, \"line\\nbreak\": 5}"
                .formatted(tooLong));

    assertRefused(
        response,
        List.of(
            "invalid_field_name:unknown_field",
            "invalid_field_name:unknown_field",
            "invalid_field_name:unknown_field",
            "invalid_field_name:unknown_field",
            "invalid_field_name:unknown_field"));
    assertThat(response.getContentAsString()).doesNotContain(tooLong, "script", "bad name");
  }

  @Test
  void nameOfSixtyFourCharactersFromTheAlphabetIsEchoed() throws Exception {
    String name = "a_b.c[0]-" + "x".repeat(55);
    MockHttpServletResponse response = post("{\"" + name + "\": 1}");

    assertRefused(response, List.of(name + ":unknown_field"));
  }

  @Test
  void textWhereANumberIsExpectedIsRefused() throws Exception {
    assertRefused(post("{\"count\": \"" + canary + "\"}"), List.of("count:invalid_format"));
    assertRefused(post("{\"count\": \"5\"}"), List.of("count:invalid_format"));
  }

  @Test
  void numberOrBooleanWhereTextIsExpectedIsRefused() throws Exception {
    assertRefused(post("{\"name\": 5}"), List.of("name:invalid_format"));
    assertRefused(post("{\"name\": true}"), List.of("name:invalid_format"));
    assertRefused(
        post("{\"items\": [{\"label\": 1.5}]}"), List.of("items[0].label:invalid_format"));
  }

  @Test
  void textWhereABooleanOrAnObjectIsExpectedIsRefused() throws Exception {
    assertRefused(post("{\"active\": \"true\"}"), List.of("active:invalid_format"));
    assertRefused(post("{\"nested\": \"" + canary + "\"}"), List.of("nested:invalid_format"));
  }

  @Test
  void wholeNumbersReachTheMethod() throws Exception {
    MockHttpServletResponse response =
        postNumbers(
            "{\"count\": 1, \"prim\": 2, \"big\": 3, \"list\": [4], \"nested\": {\"amount\": 5}}");

    assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
    assertThat(StrictBodyTestController.NUMBERS.get())
        .isEqualTo(
            new StrictBodyTestController.Numbers(
                1, 2, 3L, List.of(4), new StrictBodyTestController.Amount(5)));
  }

  @Test
  void fractionWhereAnIntegerIsExpectedIsRefusedInsteadOfTruncated() throws Exception {
    assertNumbersRefused("{\"prim\": 1, \"count\": 1.5}", "count:invalid_format");
    assertNumbersRefused("{\"prim\": 2.7}", "prim:invalid_format");
    assertNumbersRefused("{\"prim\": 1, \"big\": 3.9}", "big:invalid_format");
    assertNumbersRefused("{\"prim\": 1, \"list\": [1, 1.9]}", "list[1]:invalid_format");
    assertNumbersRefused(
        "{\"prim\": 1, \"nested\": {\"amount\": 2.5}}", "nested.amount:invalid_format");
  }

  @Test
  void numberOutsideTheRangeOfTheTypeIsRefusedWithTheField() throws Exception {
    assertNumbersRefused("{\"prim\": 1, \"count\": 2147483648}", "count:invalid_format");
    assertNumbersRefused("{\"prim\": -2147483649}", "prim:invalid_format");
    assertNumbersRefused("{\"prim\": 1, \"big\": 9223372036854775808}", "big:invalid_format");
    assertNumbersRefused("{\"prim\": 1, \"list\": [2147483648]}", "list[0]:invalid_format");
    assertNumbersRefused(
        "{\"prim\": 1, \"nested\": {\"amount\": 99999999999}}", "nested.amount:invalid_format");
  }

  @Test
  void anotherContentTypeIsStillUnsupported() throws Exception {
    MockHttpServletResponse response =
        mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(PATH)
                    .contentType(MediaType.TEXT_PLAIN)
                    .content("{\"name\": \"a\"}"))
            .andReturn()
            .getResponse();

    assertThat(response.getStatus()).isEqualTo(415);
    assertThat(StrictBodyTestController.RECEIVED.get()).isNull();
  }

  @Test
  void emptyBodyAndBodyOfAnotherShapeAreStillBadRequests() throws Exception {
    assertThat(post("").getStatus()).isEqualTo(400);
    assertThat(post("[]").getStatus()).isEqualTo(400);
    assertThat(post("{\"name\": ").getStatus()).isEqualTo(400);
    assertThat(StrictBodyTestController.RECEIVED.get()).isNull();
  }

  @Test
  void theApplicationJsonMapperAndTheJobPayloadMapperStayLenient() {
    assertThat(applicationMapper.isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES))
        .isFalse();
    Draft draft =
        applicationMapper.readValue("{\"name\": \"a\", \"extra\": 1, \"Name\": 2}", Draft.class);
    assertThat(draft.name()).isEqualTo("a");
    assertThat(
            applicationMapper.readValue("{\"name\": \"a\", \"name\": \"b\"}", Draft.class).name())
        .isEqualTo("b");
    assertThat(applicationMapper.readValue("{\"count\": \"5\"}", Draft.class).count()).isEqualTo(5);

    assertThat(JobPayload.fromJson("{\"attempt\": 1, \"attempt\": 2}").number("attempt"))
        .isEqualTo(2);
  }

  /** A chave de mapa vem do cliente: o campo sai com {@code []} no lugar dela, em toda recusa. */
  @ParameterizedTest(name = "{0} dá {1}")
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          {"colors": {"KEY": "GREEN"}}                 | colors[]:invalid_format
          {"colors": {"KEY": "RED", "KEY": "RED"}}     | colors[]:duplicate_field
          {"amounts": {"KEY": "x"}}                    | amounts[]:invalid_format
          {"amounts": {"KEY": {"KEY": 1}}}             | amounts[]:invalid_format
          {"byKey": {"KEY": 5}}                        | byKey[]:invalid_format
          {"byKey": {"KEY": {"label": 5}}}             | byKey[].label:invalid_format
          {"byKey": {"KEY": {"label": "a", "z": 1}}}   | byKey[].z:unknown_field
          {"byKey": {"KEY": {"label": "", "label": ""}}} | byKey[].label:duplicate_field
          {"lists": {"KEY": [1, "x"]}}                 | lists[][1]:invalid_format
          {"grid": {"KEY": {"KEY": "x"}}}              | grid[][]:invalid_format
          {"rows": [{"KEY": 1}, {"KEY": "x"}]}         | rows[1][]:invalid_format
          {"free": {"KEY": 1, "KEY": 2}}               | free[]:duplicate_field
          {"free": {"a": [{"KEY": 1, "KEY": 2}]}}      | free[][0][]:duplicate_field
          """)
  void mapKeyNeverEntersThePath(String body, String expected) throws Exception {
    assertRefused(
        postTo("/test/strict-body/keyed", body.replace("KEY", canary)), List.of(expected));
  }

  /** A chave que não vira o tipo do mapa também não volta. */
  @Test
  void mapKeyOfTheWrongTypeIsNotEchoed() throws Exception {
    MockHttpServletResponse response =
        postTo("/test/strict-body/keyed", "{\"byNumber\": {\"%s\": \"x\"}}".formatted(canary));

    assertRefused(response, List.of("byNumber:invalid_format"));
  }

  /** O valor fora do enum encerra a leitura: nem o erro lido antes nem o que viria depois sai. */
  @Test
  void valueOutsideAnEnumIsRefusedAlone() throws Exception {
    MockHttpServletResponse response =
        postTo(
            "/test/strict-body/keyed",
            "{\"amounts\": {\"a\": \"x\"}, \"colors\": {\"b\": \"GREEN\"}, \"name\": 5}");

    assertRefused(response, List.of("colors[]:invalid_format"));
  }

  /** O campo depois do mapa continua com o nome dele. */
  @Test
  void fieldAfterAMapKeepsItsName() throws Exception {
    MockHttpServletResponse response =
        postTo(
            "/test/strict-body/keyed",
            "{\"amounts\": {\"%s\": \"x\"}, \"name\": 5, \"other\": 1}".formatted(canary));

    assertRefused(
        response,
        List.of("amounts[]:invalid_format", "name:invalid_format", "other:unknown_field"));
  }

  private void assertNumbersRefused(String body, String expected) throws Exception {
    MockHttpServletResponse response = postNumbers(body);
    String content = response.getContentAsString();
    assertThat(response.getStatus()).as(body + " " + content).isEqualTo(422);
    JsonNode error = READER.readTree(content).get("error");
    assertThat(error.get("code").asString()).isEqualTo("validation_failed");
    List<String> fields = new ArrayList<>();
    error
        .get("fields")
        .forEach(field ->
            fields.add(field.get("field").asString() + ":" + field.get("reason").asString()));
    assertThat(fields).as(body).containsExactly(expected);
    assertThat(StrictBodyTestController.NUMBERS.get()).as(body).isNull();
  }

  private MockHttpServletResponse postNumbers(String body) throws Exception {
    return mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                    "/test/strict-body/numbers")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andReturn()
        .getResponse();
  }

  private MockHttpServletResponse post(String body) throws Exception {
    return postTo(PATH, body);
  }

  private MockHttpServletResponse postTo(String path, String body) throws Exception {
    return mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andReturn()
        .getResponse();
  }

  private void assertRefused(MockHttpServletResponse response, List<String> expected)
      throws Exception {
    String body = response.getContentAsString();
    assertThat(response.getStatus()).as(body).isEqualTo(422);
    JsonNode error = READER.readTree(body).get("error");
    assertThat(error.get("code").asString()).isEqualTo("validation_failed");
    List<String> fields = new ArrayList<>();
    error
        .get("fields")
        .forEach(field ->
            fields.add(field.get("field").asString() + ":" + field.get("reason").asString()));
    assertThat(fields).containsExactlyInAnyOrderElementsOf(expected);
    assertThat(body).doesNotContain(canary);
    assertThat(READER.readTree(body).get("request_id").asString())
        .isEqualTo(response.getHeader("X-Request-Id"));
    assertThat(StrictBodyTestController.RECEIVED.get()).isNull();
  }
}
