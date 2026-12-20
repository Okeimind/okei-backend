package io.github.okeimind.api.contract;

import static io.github.okeimind.api.contract.OpenApiConformanceTest.node;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.node.ObjectNode;

/**
 * Lint do contrato {@code docs/api/openapi.yaml}: nomes de identificador, link e token de
 * assinatura, segredo em exemplo, corpo de requisição fechado, conteúdo público e as convenções
 * comuns (datas, paginação, conta-alvo, respostas comuns e esquema de erro). Cada regra tem isca,
 * sobre uma cópia do contrato.
 */
class OpenApiLintTest {

  private final OpenApiContract contract = OpenApiContract.load();

  @Test
  void contractPassesEveryLintRule() {
    assertThat(ContractLint.identifiers(contract)).isEmpty();
    assertThat(ContractLint.signingLink(contract)).isEmpty();
    assertThat(ContractLint.secrets(contract, contract.text())).isEmpty();
    assertThat(ContractLint.closedRequestBodies(contract)).isEmpty();
    assertThat(ContractLint.publicContent(contract.text())).isEmpty();
    assertThat(ContractConventions.problems(contract)).isEmpty();
  }

  @Test
  void contractHasNoTermOfTheForbiddenList() throws IOException {
    String location = System.getenv("OKEI_FORBIDDEN_TERMS_FILE");
    assumeTrue(
        location != null && Files.isReadable(Path.of(location)),
        "OKEI_FORBIDDEN_TERMS_FILE não aponta uma lista legível");
    List<String> terms = Files.readAllLines(Path.of(location), StandardCharsets.UTF_8);

    assertThat(ContractLint.forbiddenTerms(contract.text(), terms))
        .as("termos proibidos no contrato (a contagem não revela o termo)")
        .isZero();
  }

  // Convenções

  @Test
  void dateOutsideTheTimestampSchemaOrInstantWithAnOffsetFails() {
    OpenApiContract date = contract.copy();
    node(date, "/components/schemas/Envelope/properties")
        .putObject("signed_on")
        .put("type", "string")
        .put("format", "date");
    OpenApiContract dateTime = contract.copy();
    node(dateTime, "/components/schemas/Envelope/properties/created_at")
        .put("type", "string")
        .put("format", "date-time")
        .remove("$ref");
    OpenApiContract offset = contract.copy();
    node(offset, "/paths/~1envelopes~1{id}/get/responses/200/content/application~1json/example")
        .put("created_at", "2026-12-11T10:15:30-03:00");

    assertThat(ContractConventions.dates(date)).anyMatch(p -> p.startsWith("format date at"));
    assertThat(ContractConventions.dates(dateTime))
        .anyMatch(p -> p.startsWith("date-time outside the Timestamp schema"));
    assertThat(ContractConventions.dates(offset)).anyMatch(p -> p.startsWith("instant without Z"));
  }

  @Test
  void listWithoutTheCursorParametersOrTheNextCursorFails() {
    OpenApiContract parameter = contract.copy();
    ((tools.jackson.databind.node.ArrayNode)
            parameter.root().at("/paths/~1accounts/get/parameters"))
        .removeAll();
    OpenApiContract property = contract.copy();
    node(property, "/components/schemas/AccountList/properties").remove("next_cursor");
    OpenApiContract limit = contract.copy();
    node(limit, "/components/parameters/Limit/schema").put("maximum", 500);

    assertThat(ContractConventions.pagination(parameter))
        .contains("GET /v1/accounts (listAccounts) lists without the Cursor parameter");
    assertThat(ContractConventions.pagination(property))
        .contains("#/components/schemas/AccountList without next_cursor");
    assertThat(ContractConventions.pagination(limit))
        .contains("limit must have default 20 and maximum 100");
  }

  @Test
  void businessOperationWithoutTheTargetAccountMarkFails() {
    OpenApiContract bait = contract.copy();
    node(bait, "/paths/~1envelopes/post").remove(ContractConventions.TARGET_ACCOUNT);

    assertThat(ContractConventions.targetAccount(bait))
        .containsExactly(
            "POST /v1/envelopes (createEnvelope) is neither an organization route nor marked "
                + ContractConventions.TARGET_ACCOUNT);
  }

  @Test
  void organizationRouteWithTheMarkOrMarkWithoutTheParameterFails() {
    OpenApiContract organization = contract.copy();
    node(organization, "/paths/~1accounts/get").put(ContractConventions.TARGET_ACCOUNT, "required");
    OpenApiContract parameter = contract.copy();
    ((tools.jackson.databind.node.ArrayNode)
            parameter.root().at("/paths/~1events~1{id}/get/parameters"))
        .removeAll();
    OpenApiContract value = contract.copy();
    node(value, "/paths/~1events~1{id}/get").put(ContractConventions.TARGET_ACCOUNT, "optional");

    assertThat(ContractConventions.targetAccount(organization))
        .contains(
            "GET /v1/accounts (listAccounts) is an organization route and requires a target"
                + " account");
    assertThat(ContractConventions.targetAccount(parameter))
        .contains(
            "GET /v1/events/{id} (getEvent) requires a target account without the account_id"
                + " parameter");
    assertThat(ContractConventions.targetAccount(value))
        .anyMatch(p -> p.startsWith("GET /v1/events/{id} (getEvent) has x-target-account"));
  }

  @Test
  void operationWithoutTheCommonResponsesFails() {
    OpenApiContract bait = contract.copy();
    node(bait, "/paths/~1envelopes/post/responses").remove(List.of("409", "413", "429"));
    OpenApiContract headers = contract.copy();
    node(headers, "/components/responses/TooManyRequests/headers").remove("Retry-After");

    assertThat(ContractConventions.commonResponses(bait))
        .containsExactlyInAnyOrder(
            "POST /v1/envelopes (createEnvelope) lacks the 429 response"
                + " #/components/responses/TooManyRequests",
            "POST /v1/envelopes (createEnvelope) lacks the 413 response"
                + " #/components/responses/PayloadTooLarge",
            "POST /v1/envelopes (createEnvelope) lacks the 409 response"
                + " #/components/responses/Conflict");
    assertThat(ContractConventions.commonResponses(headers))
        .contains("429 response without Retry-After");
  }

  @Test
  void errorSchemaWithoutTheFieldsLimitFails() {
    OpenApiContract bait = contract.copy();
    node(bait, "/components/schemas/Error/properties/error/properties/fields").remove("maxItems");
    node(bait, "/components/schemas/Error/properties/error/properties").remove("fields_truncated");

    assertThat(ContractConventions.errorSchema(bait))
        .containsExactly(
            "Error.fields without maxItems 20", "Error without the boolean fields_truncated");
  }

  // Identificadores

  @Test
  void identifierNamesOutsideTheConventionFail() {
    for (String name :
        List.of("envelopeId", "uuid", "identifier", "signer_number", "envelope_uuid")) {
      OpenApiContract bait = contract.copy();
      node(bait, "/components/schemas/Envelope/properties").putObject(name).put("type", "string");

      assertThat(ContractLint.identifiers(bait))
          .as(name)
          .anyMatch(problem ->
              problem.contains("must be id or <resource>_id") && problem.endsWith("/" + name));
    }
  }

  @Test
  void integerIdFails() {
    OpenApiContract bait = contract.copy();
    node(bait, "/components/schemas/Envelope/properties/id").put("type", "integer");

    assertThat(ContractLint.identifiers(bait))
        .anyMatch(problem ->
            problem.startsWith("identifier must be type string")
                && problem.endsWith("Envelope/properties/id"));
  }

  @Test
  void referenceToAResourceThatDoesNotExistFails() {
    OpenApiContract bait = contract.copy();
    node(bait, "/components/schemas/Event/properties").putObject("foo_id").put("type", "string");

    assertThat(ContractLint.identifiers(bait))
        .anyMatch(problem ->
            problem.startsWith("reference to an unknown resource") && problem.endsWith("foo_id"));
  }

  @Test
  void twoNamesForTheSameIdFail() {
    OpenApiContract uuid = contract.copy();
    node(uuid, "/components/schemas/Envelope/properties")
        .putObject("envelope_uuid")
        .put("type", "string");
    OpenApiContract reference = contract.copy();
    node(reference, "/components/schemas/Envelope/properties")
        .putObject("envelope_id")
        .put("type", "string");

    assertThat(ContractLint.identifiers(uuid)).isNotEmpty();
    assertThat(ContractLint.identifiers(reference))
        .anyMatch(problem -> problem.startsWith("two names for the id of envelope"));
  }

  @Test
  void idOutsideAResourceFails() {
    OpenApiContract bait = contract.copy();
    node(bait, "/components/schemas/Usage/properties").putObject("id").put("type", "string");

    assertThat(ContractLint.identifiers(bait))
        .anyMatch(problem -> problem.startsWith("id outside a resource"));
  }

  @Test
  void pathAndQueryParametersFollowTheSameRule() {
    OpenApiContract path = contract.copy();
    node(path, "/components/parameters/SignerId").put("name", "signerId");
    OpenApiContract query = contract.copy();
    node(query, "/components/parameters/UsageAccountId").put("name", "account_uuid");
    OpenApiContract unknown = contract.copy();
    node(unknown, "/components/parameters/UsageAccountId").put("name", "foo_id");
    OpenApiContract integer = contract.copy();
    node(integer, "/components/parameters/Id/schema").put("type", "integer");

    assertThat(ContractLint.identifiers(path))
        .anyMatch(problem -> problem.contains("path parameter signerId"));
    assertThat(ContractLint.identifiers(query))
        .anyMatch(problem -> problem.contains("query parameter account_uuid"));
    assertThat(ContractLint.identifiers(unknown))
        .anyMatch(problem ->
            problem.startsWith("reference to an unknown resource")
                && problem.contains("query parameter foo_id"));
    assertThat(ContractLint.identifiers(integer))
        .anyMatch(problem ->
            problem.startsWith("identifier must be type string")
                && problem.contains("path parameter id"));
  }

  // Link e token

  @Test
  void signingUrlInAnotherSchemaFails() {
    OpenApiContract bait = contract.copy();
    node(bait, "/components/schemas/Signer/properties")
        .putObject("signing_url")
        .put("type", "string");

    assertThat(ContractLint.signingLink(bait))
        .contains("signing_url outside the allowed schemas: #/components/schemas/Signer");
  }

  @Test
  void signingUrlSchemaInAnotherResponseOrInARequestFails() {
    OpenApiContract response = contract.copy();
    node(response, "/components/schemas/Envelope/properties/signers/items")
        .put("$ref", "#/components/schemas/CreatedSigner");
    OpenApiContract request = contract.copy();
    node(request, "/components/schemas/EnvelopeCreate/properties/signers/items")
        .put("$ref", "#/components/schemas/CreatedSigner");

    assertThat(ContractLint.signingLink(response))
        .anyMatch(problem ->
            problem.startsWith("CreatedSigner used in the response of GET /v1/envelopes/{id}"));
    assertThat(ContractLint.signingLink(request))
        .anyMatch(problem ->
            problem.startsWith("CreatedSigner used in the request of POST /v1/envelopes"));
  }

  @Test
  void signingUrlAsParameterInAnExampleOrInADescriptionFails() {
    OpenApiContract parameter = contract.copy();
    node(parameter, "/components/parameters/ExternalReference").put("name", "signing_url");
    OpenApiContract example = contract.copy();
    node(
            example,
            "/paths/~1envelopes~1{id}/get/responses/200/content/application~1json/example/signers/0")
        .put("signing_url", "https://sign.example.com/s/abc");
    OpenApiContract description = contract.copy();
    node(description, "/paths/~1envelopes~1{id}~1signers~1{signer_id}/get")
        .put("description", "Devolve o signatário com o signing_url.");

    assertThat(ContractLint.signingLink(parameter))
        .anyMatch(problem -> problem.startsWith("parameter named signing_url"));
    assertThat(ContractLint.signingLink(example))
        .anyMatch(problem -> problem.startsWith("example with signing_url"));
    assertThat(ContractLint.signingLink(description))
        .anyMatch(problem ->
            problem.startsWith("description of GET /v1/envelopes/{id}/signers/{signer_id}"));
  }

  @Test
  void linkOrTokenPropertyInReminderListEventOrWebhookResponsesFails() {
    String[][] baits = {
      {"SignerReminder", "token"},
      {"EnvelopeList", "signing_link"},
      {"Event", "link"},
      {"WebhookEndpoint", "signing_token"},
    };
    for (String[] bait : baits) {
      OpenApiContract copy = contract.copy();
      node(copy, "/components/schemas/" + bait[0] + "/properties")
          .putObject(bait[1])
          .put("type", "string");

      assertThat(ContractLint.signingLink(copy))
          .as(bait[0] + "." + bait[1])
          .contains("property named " + bait[1] + " at #/components/schemas/" + bait[0]);
    }
  }

  @Test
  void reminderWithoutTheNoteFails() {
    OpenApiContract bait = contract.copy();
    node(bait, "/paths/~1envelopes~1{id}~1signers~1{signer_id}~1remind/post")
        .put("description", "Registra o lembrete.");

    assertThat(ContractLint.signingLink(bait))
        .contains("the reminder does not say that it " + ContractLint.REMINDER_NOTE);
  }

  // Segredos

  @Test
  void textInTheApiKeyFormatFails() {
    String key = "ak_" + "live_" + randomHex(16) + "." + randomHex(20);
    OpenApiContract inExample = contract.copy();
    node(
            inExample,
            "/paths/~1events~1{id}/get/responses/200/content/application~1json/example/data")
        .put("note", key);
    OpenApiContract inText = OpenApiContract.parse(contract.text() + "\n# " + key + "\n");

    assertThat(ContractLint.secrets(inExample, inExample.text()))
        .contains("text in the API key format");
    assertThat(ContractLint.secrets(inText, inText.text())).contains("text in the API key format");
  }

  @Test
  void exampleWithAKeySecretTokenOrAuthorizationValueFails() {
    for (String name : List.of("api_key", "secret", "token", "Authorization", "password")) {
      OpenApiContract bait = contract.copy();
      node(bait, "/paths/~1events~1{id}/get/responses/200/content/application~1json/example/data")
          .put(name, "valor-" + randomHex(4));

      assertThat(ContractLint.secrets(bait, bait.text()))
          .as(name)
          .anyMatch(problem -> problem.startsWith("example with " + name));
    }
    OpenApiContract bearer = contract.copy();
    node(bearer, "/paths/~1events~1{id}/get/responses/200/content/application~1json/example/data")
        .put("header", "Bearer " + randomHex(8));

    assertThat(ContractLint.secrets(bearer, bearer.text()))
        .anyMatch(problem -> problem.startsWith("example with a Bearer value"));
  }

  // Corpo fechado

  @Test
  void requestBodyThatAcceptsUndeclaredFieldsFails() {
    OpenApiContract nested = contract.copy();
    node(nested, "/components/schemas/EvidenceInput").remove("additionalProperties");
    OpenApiContract open = contract.copy();
    node(open, "/components/schemas/AccountCreate").put("additionalProperties", true);
    OpenApiContract allOf = contract.copy();
    ObjectNode cancel = node(allOf, "/components/schemas/EnvelopeCancel");
    cancel.putArray("allOf").addObject().put("$ref", "#/components/schemas/AccountUpdate");

    assertThat(ContractLint.closedRequestBodies(nested))
        .anyMatch(problem -> problem.contains("EvidenceInput"));
    assertThat(ContractLint.closedRequestBodies(open))
        .anyMatch(problem -> problem.contains("AccountCreate"));
    assertThat(ContractLint.closedRequestBodies(allOf))
        .anyMatch(problem -> problem.contains("EnvelopeCancel"));
  }

  // Conteúdo público

  @Test
  void internalContentOrPersonalDataFails() {
    // Os identificadores internos são montados aqui, para não ficarem literais no código.
    String[][] baits = {
      {
        "Ver " + traceId("FR", "12") + " e a decisão " + traceId("DP", "9") + ".",
        "internal trace identifier"
      },
      {"Conforme a " + traceId("OKEI", "4.1a") + ".", "internal trace identifier"},
      {"Definido na " + "st" + "ory" + " da API.", "internal process word"},
      {"Servidor em https://api.interno.empresa.local/v1.", "URL with a real host"},
      {"Banco em 10.0.3.7.", "IP address"},
      {"Contato: fulano.silva@gmail.com", "e-mail outside the fictitious domains"},
      {"Telefone +5571988887777.", "phone number that is not fictitious"},
      {"CPF 123.456.789-09.", "number in the CPF format"},
    };
    for (String[] bait : baits) {
      String text = contract.text() + "\n# " + bait[0] + "\n";

      assertThat(ContractLint.publicContent(text)).as(bait[0]).contains(bait[1]);
    }
    assertThat(ContractLint.publicContent("pessoa@example.com, +5500900000001, https://x.test/a"))
        .isEmpty();
  }

  @Test
  void termOfTheForbiddenListIsFoundWithoutBeingRevealed(@TempDir Path directory)
      throws IOException {
    String term = "isca" + UUID.randomUUID().toString().replace("-", "");
    Path list = directory.resolve("termos.txt");
    Files.writeString(list, "# lista de teste\n\n" + term + "\n", StandardCharsets.UTF_8);
    List<String> terms = Files.readAllLines(list, StandardCharsets.UTF_8);

    assertThat(ContractLint.forbiddenTerms(contract.text(), terms)).isZero();
    assertThat(
            ContractLint.forbiddenTerms(
                contract.text() + "\n# " + term.toUpperCase() + "\n", terms))
        .isEqualTo(1);
  }

  private static String traceId(String prefix, String number) {
    return prefix + "-" + number;
  }

  private static String randomHex(int bytes) {
    byte[] random = new byte[bytes];
    new SecureRandom().nextBytes(random);
    return HexFormat.of().formatHex(random);
  }
}
