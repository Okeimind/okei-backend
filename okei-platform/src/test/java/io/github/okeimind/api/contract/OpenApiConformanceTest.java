package io.github.okeimind.api.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import contractbaits.AnyMethodBait;
import contractbaits.EnvelopeSearchBait;
import contractbaits.EventBait;
import contractbaits.ListingBait;
import contractbaits.ListingFilterBait;
import contractbaits.RenamedVariableBait;
import contractbaits.RequestParamListingBait;
import contractbaits.TargetAccountBait;
import contractbaits.UndeclaredListingBait;
import contractbaits.UndocumentedRouteBait;
import contractbaits.UsageScopeBait;
import contractbaits.WildcardBait;
import io.github.okeimind.api.ApiRole;
import io.github.okeimind.api.contract.MvcRoutes.Route;
import io.github.okeimind.api.contract.TooManyRequestsContract.Origin;
import io.github.okeimind.api.paging.Direction;
import io.github.okeimind.api.paging.InvalidCursorException;
import io.github.okeimind.api.paging.ListingDeclaration;
import io.github.okeimind.api.paging.ListingDeclaration.FilterDeclaration;
import io.github.okeimind.api.paging.Paging;
import io.github.okeimind.api.paging.UnknownParameterException;
import io.github.okeimind.api.ratelimit.RateLimitHeaders;
import io.github.okeimind.api.ratelimit.RateLimitPolicy;
import io.github.okeimind.api.ratelimit.RateLimitResponses;
import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.FieldViolation;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.tenancy.TenantScope;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.NestedTestConfiguration;
import org.springframework.test.context.NestedTestConfiguration.EnclosingConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Contrato {@code docs/api/openapi.yaml} contra ele mesmo e contra as rotas que o Spring MVC
 * registra. O contexto principal é o de produção, sem controller de teste. As iscas, cada uma com a
 * asserção de falha, alteram uma cópia do contrato ou sobem um contexto à parte com os controllers
 * do pacote {@code contractbaits}.
 */
@SpringBootTest(properties = TestEnvironments.OUTSIDE_LOCAL_MODE)
@ApiRole
class OpenApiConformanceTest {

  private final OpenApiContract contract = OpenApiContract.load();

  @Autowired
  @Qualifier("requestMappingHandlerMapping")
  private RequestMappingHandlerMapping mapping;

  @Test
  void contractPassesTheStructuralChecks() {
    assertThat(ContractStructure.problems(contract)).isEmpty();
  }

  @Test
  void contractCoversTheResourcesOfTheIntegrationApi() {
    assertThat(contract.operations())
        .extracting(OpenApiContract.Operation::toString)
        .contains(
            "POST /v1/envelopes (createEnvelope)",
            "GET /v1/envelopes/{id} (getEnvelope)",
            "GET /v1/envelopes (listEnvelopes)",
            "GET /v1/documents/{id}/signed (downloadSignedDocument)",
            "GET /v1/events/{id} (getEvent)",
            "POST /v1/accounts (createAccount)",
            "GET /v1/usage (getUsage)");
    assertThat(contract.operation("listEnvelopes").parameters().toString())
        .contains("ExternalReference");
    assertThat(contract.operation("getUsage").parameters().toString())
        .contains("UsageAccountId", "Period");
  }

  @Test
  void productionRoutesMatchTheContractInBothDirections() {
    List<Route> routes = MvcRoutes.of(mapping);

    assertThat(RouteConformance.divergences(contract, routes)).isEmpty();
    System.out.println(
        "OpenAPI: "
            + RouteConformance.planned(contract)
            + " planned operations out of "
            + contract.operations().size());
  }

  @Test
  void productionMappingHasTheContainerErrorRouteOnlyOutsideTheApi() {
    assertThat(MvcRoutes.of(mapping))
        .extracting(Route::path)
        .allMatch(path -> path.equals("/error") || path.startsWith("/v1/"));
  }

  /**
   * Os valores da paginação no contrato são os do código: {@code limit} de 1 a 100 com padrão 20,
   * os códigos {@code invalid_cursor} e {@code unknown_parameter} no catálogo com o status 400, sem
   * reserva, o motivo {@code duplicate_parameter} do 400 no parâmetro {@code Limit} e os motivos
   * {@code out_of_range}, {@code invalid_format} e {@code too_long} do 422.
   */
  @Test
  void pagingValuesOfTheContractAreTheConstantsOfTheCode() {
    var limit = contract.root().at("/components/parameters/Limit");

    assertThat(limit.at("/schema/default").asInt()).isEqualTo(Paging.DEFAULT_LIMIT).isEqualTo(20);
    assertThat(limit.at("/schema/maximum").asInt()).isEqualTo(Paging.MAX_LIMIT).isEqualTo(100);
    assertThat(limit.at("/schema/minimum").asInt()).isEqualTo(1);
    assertThat(limit.path("name").asString()).isEqualTo(Paging.LIMIT);
    assertThat(contract.root().at("/components/parameters/Cursor/name").asString())
        .isEqualTo(Paging.CURSOR);
    assertThat(ErrorCatalog.has(contract, 400, InvalidCursorException.CODE)).isTrue();
    assertThat(ErrorCatalog.has(contract, 400, UnknownParameterException.CODE)).isTrue();
    assertThat(ErrorCatalog.entries(contract))
        .filteredOn(entry ->
            entry.code().equals(InvalidCursorException.CODE)
                || entry.code().equals(UnknownParameterException.CODE))
        .extracting(ErrorCatalog.Entry::reserved)
        .containsOnly("");
    assertThat(limit.path("description").asString().replaceAll("\\s+", " "))
        .contains(
            "`" + Paging.DUPLICATE_PARAMETER + "`",
            "400 `bad_request`",
            "`" + Paging.OUT_OF_RANGE + "`",
            "`" + Paging.INVALID_FORMAT + "`");
    assertThat(validationFailedText())
        .contains(
            "`" + Paging.OUT_OF_RANGE + "` para `limit`", "`" + Paging.TOO_LONG + "` para filtro");
  }

  /** Motivos das regras de campo, na ordem do contrato. */
  private static final List<String> FIELD_REASONS =
      List.of("required", "too_short", "too_long", "out_of_range", "invalid_format");

  /** Os outros motivos do 422, os da leitura do corpo. */
  private static final Set<String> OTHER_REASONS = Set.of("unknown_field", "duplicate_field");

  /** Nomes em snake_case do texto que não são motivo: propriedades, parâmetros e códigos. */
  private static final Set<String> OTHER_NAMES =
      Set.of(
          "validation_failed",
          "fields_truncated",
          "account_id",
          "idempotency_key_reused",
          "fields",
          "field",
          "limit",
          "true");

  @Test
  void validationFailedDescribesTheReasonsOfTheFieldRules() {
    String text = validationFailedText();

    for (String reason : FIELD_REASONS) {
      assertThat(text).as(reason).contains("`" + reason + "`");
    }
    assertThat(text)
        .contains(
            "nesta ordem: `required`, `too_short`, `too_long`, `out_of_range`, `invalid_format`.")
        .contains("na ordem dos campos no esquema da operação")
        .contains(
            "Um parâmetro ausente ou fora do tipo declarado é recusado antes de o corpo ser"
                + " conferido. Entre os parâmetros que a operação liga um a um (caminho, consulta e"
                + " cabeçalho), a resposta traz só o primeiro nessa situação. Os parâmetros de"
                + " paginação e de filtro de uma listagem são conferidos juntos, e a resposta traz"
                + " todos os que falharam, na ordem em que a operação os declara.");
    assertThat(unknownReasons(text)).isEmpty();
    assertThat(unknownReasons(text + " O motivo `not_blank` ou `size`."))
        .containsExactly("not_blank", "size");
  }

  /** O tipo e a presença do corpo, com o mesmo texto no catálogo e na resposta comum. */
  @Test
  void bodyTypeAndUnexpectedBodyAreDescribedInTheCatalogAndInTheResponses() {
    String type =
        "Corpo com `Content-Type` diferente do que a operação aceita: `application/json`, com"
            + " `charset=utf-8` ou sem parâmetro, ou o tipo declarado na operação de envio"
            + " binário.";
    String unexpected = "com corpo em operação sem corpo e em `GET`, `HEAD` ou `DELETE`";

    assertThat(catalogText("unsupported_media_type")).isEqualTo(type);
    assertThat(responseText("UnsupportedMediaType")).isEqualTo(type);
    assertThat(catalogText("bad_request"))
        .isEqualTo(
            "Requisição malformada ou que o servidor não consegue ler, ou " + unexpected + ".");
    assertThat(responseText("BadRequest"))
        .startsWith("Requisição " + unexpected + ", ou malformada");
  }

  private String catalogText(String code) {
    for (var entry : contract.root().at("/components/schemas/Error/x-error-codes")) {
      if (code.equals(entry.path("code").asString(""))) {
        return entry.path("description").asString();
      }
    }
    throw new AssertionError("no catalog entry for " + code);
  }

  /** Nomes entre crases que não são motivo conhecido nem outro nome do contrato. */
  private static List<String> unknownReasons(String text) {
    return Pattern.compile("`([a-z]+(?:_[a-z]+)*)`")
        .matcher(text)
        .results()
        .map(match -> match.group(1))
        .filter(name ->
            !FIELD_REASONS.contains(name)
                && !OTHER_REASONS.contains(name)
                && !OTHER_NAMES.contains(name))
        .toList();
  }

  private String validationFailedText() {
    return responseText("ValidationFailed");
  }

  private String responseText(String name) {
    return contract
        .root()
        .at("/components/responses/" + name + "/description")
        .asString()
        .replaceAll("\\s+", " ");
  }

  /**
   * O {@code account_id} repetido no contrato é o do código: 400 {@code bad_request} com {@code
   * duplicate_parameter} no parâmetro e no 400, e o 422 não lista mais esse motivo.
   */
  @Test
  void repeatedTargetAccountInTheContractIsABadRequest() {
    var account = contract.root().at("/components/parameters/AccountId");

    assertThat(account.path("name").asString()).isEqualTo("account_id");
    assertThat(description(account))
        .contains(
            "repetido recebe 400 `bad_request` nomeando `account_id` com o motivo `"
                + Paging.DUPLICATE_PARAMETER
                + "`",
            "422 `validation_failed` com o motivo `" + Paging.INVALID_FORMAT + "`");
    assertThat(description(contract.root().at("/components/responses/BadRequest")))
        .contains("`account_id` ou `limit` repetido", "`" + Paging.DUPLICATE_PARAMETER + "`");
    assertThat(description(contract.root().at("/components/responses/ValidationFailed")))
        .contains("No `account_id`, o motivo é")
        .doesNotContain(Paging.DUPLICATE_PARAMETER);
  }

  private static String description(JsonNode node) {
    return node.path("description").asString().replaceAll("\\s+", " ");
  }

  /**
   * O limite de requisições no contrato é o do código: os nomes dos três cabeçalhos são as
   * constantes do limitador, {@code rate_limited} está no catálogo com o 429, e os valores de 600
   * por minuto, rajada de 100 e piso de 60 estão na descrição.
   */
  @Test
  void rateLimitValuesOfTheContractAreTheConstantsOfTheCode() {
    var headers = contract.root().at("/components/responses/TooManyRequests/headers");

    assertThat(ContractConventions.RATE_LIMIT_HEADERS)
        .containsExactly(
            RateLimitHeaders.LIMIT, RateLimitHeaders.REMAINING, RateLimitHeaders.RESET);
    for (String header : ContractConventions.RATE_LIMIT_HEADERS) {
      assertThat(headers.has(header)).as(header).isTrue();
    }
    assertThat(headers.has("Retry-After")).isTrue();
    assertThat(ErrorCatalog.has(contract, 429, RateLimitResponses.CODE)).isTrue();
    String description = contract.root().at("/info/description").asString().replaceAll("\\s+", " ");
    assertThat(description)
        .contains(
            RateLimitPolicy.DEFAULT.perMinute()
                + " por minuto com rajada de "
                + RateLimitPolicy.DEFAULT.burst(),
            "nunca abaixo de " + RateLimitPolicy.FLOOR_PER_MINUTE + " por minuto");
    assertThat(ContractConventions.rateLimitHeaders(contract)).isEmpty();
  }

  /** Em toda listagem, os itens do 422 saem na ordem em que o contrato declara os parâmetros. */
  @Test
  void listingRefusalsFollowTheParameterOrderOfTheContract() {
    Map<String, List<String>> declared = listingParameters(contract);

    assertThat(declared)
        .containsOnlyKeys(
            "listEnvelopes",
            "listWebhookEndpoints",
            "listWebhookDeliveries",
            "listAccounts",
            "listCredentials",
            "getUsage");
    assertThat(declared.get("listEnvelopes")).containsExactly("limit", "external_reference");
    assertThat(declared.get("getUsage")).containsExactly("limit", "period");
    declared.forEach(
        (operation, names) -> assertThat(refusedParameters(names)).as(operation).isEqualTo(names));
  }

  @Test
  void filterDeclaredBeforeTheLimitDoesNotMatchTheOrderOfTheRefusals() {
    OpenApiContract bait = contract.copy();
    ArrayNode parameters = (ArrayNode) bait.root().at("/paths/~1envelopes/get").path("parameters");
    parameters.insert(0, parameters.remove(parameters.size() - 1));
    List<String> names = listingParameters(bait).get("listEnvelopes");

    assertThat(names).containsExactly("external_reference", "limit");
    assertThat(refusedParameters(names)).isNotEqualTo(names);
  }

  /**
   * O {@code limit} e os filtros de cada operação com {@code limit}, na ordem do contrato. O {@code
   * account_id} é conferido antes, pela autenticação, e o {@code cursor} tem resposta própria.
   */
  private static Map<String, List<String>> listingParameters(OpenApiContract contract) {
    Map<String, List<String>> listings = new LinkedHashMap<>();
    for (OpenApiContract.Operation operation : contract.operations()) {
      List<String> names = new ArrayList<>();
      for (JsonNode parameter : operation.parameters()) {
        JsonNode resolved = contract.resolve(parameter);
        String name = resolved.path("name").asString("");
        if (resolved.path("in").asString("").equals("query")
            && !name.equals(Paging.ACCOUNT_ID)
            && !name.equals(Paging.CURSOR)) {
          names.add(name);
        }
      }
      if (names.contains(Paging.LIMIT)) {
        listings.put(operation.operationId(), names);
      }
    }
    return listings;
  }

  /** Os itens que o leitor da listagem devolve com todos inválidos, na consulta ao contrário. */
  private static List<String> refusedParameters(List<String> names) {
    List<FilterDeclaration> filters =
        names.stream()
            .filter(name -> !name.equals(Paging.LIMIT))
            .map(name -> FilterDeclaration.exact(name, 255))
            .toList();
    ListingDeclaration listing =
        new ListingDeclaration("test_items", Direction.NEWEST_FIRST, filters, true);
    String query =
        names.reversed().stream().map(name -> name + "=").collect(Collectors.joining("&"));
    TenantScope scope = TenantScope.account("production", UUID.randomUUID(), UUID.randomUUID());
    byte[] key = new byte[32];
    new SecureRandom().nextBytes(key);

    DomainException refused =
        catchThrowableOfType(
            DomainException.class, () -> new Paging(key).read(query, listing, scope));
    return refused.fields().stream().map(FieldViolation::field).toList();
  }

  /** O 429 comum diz quando os cabeçalhos da credencial vêm e quando não vêm. */
  @Test
  void tooManyRequestsTellsWhenTheRateLimitHeadersCome() {
    assertThat(responseText("TooManyRequests"))
        .contains(
            "O `Retry-After` vem em todo 429.",
            "opcionais: vêm quando ela foi reconhecida",
            "não vêm no 429 das falhas de autenticação repetidas nem no das rotas públicas");
    for (String header : ContractConventions.RATE_LIMIT_HEADERS) {
      var declared = contract.root().at("/components/responses/TooManyRequests/headers/" + header);
      assertThat(description(declared)).startsWith("Só quando a credencial foi reconhecida");
    }
  }

  // Iscas do contrato quebrado

  /** Sem o {@code required: false}, o contrato promete os três também a quem não os recebe. */
  @Test
  void tooManyRequestsWithARequiredOrMissingHeaderFails() {
    List<String> credential =
        List.of("Retry-After", "X-RateLimit-Limit", "X-RateLimit-Remaining", "X-RateLimit-Reset");
    List<String> retryOnly = List.of("retry-after");
    OpenApiContract required = contract.copy();
    node(required, "/components/responses/TooManyRequests/headers/X-RateLimit-Reset")
        .put("required", true);
    OpenApiContract silent = contract.copy();
    node(silent, "/components/responses/TooManyRequests/headers/X-RateLimit-Reset")
        .remove("required");
    OpenApiContract missing = contract.copy();
    node(missing, "/components/responses/TooManyRequests/headers").remove("X-RateLimit-Reset");

    assertThat(TooManyRequestsContract.problems(contract, Origin.CREDENTIAL, credential)).isEmpty();
    for (Origin origin : List.of(Origin.AUTHENTICATION_FAILURES, Origin.PUBLIC_ROUTE)) {
      assertThat(TooManyRequestsContract.problems(contract, origin, retryOnly)).isEmpty();
      assertThat(TooManyRequestsContract.problems(contract, origin, credential)).hasSize(3);
      for (OpenApiContract bait : List.of(required, silent)) {
        assertThat(TooManyRequestsContract.problems(bait, origin, retryOnly))
            .containsExactly(
                "429 of " + origin + " lacks X-RateLimit-Reset, not declared optional");
      }
    }
    assertThat(TooManyRequestsContract.problems(contract, Origin.CREDENTIAL, retryOnly)).hasSize(3);
    assertThat(TooManyRequestsContract.problems(missing, Origin.CREDENTIAL, credential))
        .containsExactly("429 does not declare X-RateLimit-Reset");
    assertThat(ContractConventions.commonResponses(required))
        .containsExactly("429 response with X-RateLimit-Reset not declared optional");
    assertThat(ContractConventions.commonResponses(silent))
        .containsExactly("429 response with X-RateLimit-Reset not declared optional");
  }

  @Test
  void responseWithoutTheRateLimitHeadersFails() {
    OpenApiContract bait = contract.copy();
    node(bait, "/paths/~1envelopes~1{id}/get/responses/200/headers").remove("X-RateLimit-Reset");
    node(bait, "/components/responses/NotFound/headers").remove("X-RateLimit-Remaining");

    assertThat(ContractConventions.rateLimitHeaders(bait))
        .contains(
            "GET /v1/envelopes/{id} (getEnvelope) 200 response without X-RateLimit-Reset",
            "GET /v1/envelopes/{id} (getEnvelope) 404 response without X-RateLimit-Remaining");
  }

  /** Status que sai antes do limite, com um dos cabeçalhos: o contrato promete o que não vem. */
  @Test
  void responseBeforeTheLimitWithTheRateLimitHeadersFails() {
    for (String name :
        List.of("BadRequest", "Unauthorized", "PayloadTooLarge", "UnsupportedMediaType")) {
      OpenApiContract bait = contract.copy();
      node(bait, "/components/responses/" + name + "/headers").putObject("X-RateLimit-Limit");
      String status =
          switch (name) {
            case "BadRequest" -> "400";
            case "Unauthorized" -> "401";
            case "PayloadTooLarge" -> "413";
            default -> "415";
          };

      assertThat(ContractConventions.rateLimitHeaders(bait))
          .as(name)
          .isNotEmpty()
          .allMatch(problem ->
              problem.endsWith(" " + status + " response before the limit with X-RateLimit-Limit"));
    }

    OpenApiContract admission = contract.copy();
    ObjectNode responses = node(admission, "/paths/~1envelopes~1{id}/get/responses");
    responses.set("503", responses.get("200").deepCopy());

    assertThat(ContractConventions.rateLimitHeaders(admission))
        .contains(
            "GET /v1/envelopes/{id} (getEnvelope) 503 response before the limit with"
                + " X-RateLimit-Limit");
  }

  @Test
  void operationWithoutResponsesFails() {
    OpenApiContract bait = contract.copy();
    node(bait, "/paths/~1envelopes~1{id}/get").remove("responses");

    assertThat(ContractStructure.problems(bait))
        .anyMatch(problem -> problem.contains("getEnvelope) has no responses"));
  }

  @Test
  void repeatedKeyInTheYamlFails() {
    String repeated =
        contract
            .text()
            .replace(
                "      operationId: getEvent\n",
                "      operationId: getEvent\n      x-scopes: [envelopes:write]\n");

    assertThat(repeated).isNotEqualTo(contract.text());
    assertThatThrownBy(() -> OpenApiContract.parse(repeated))
        .hasMessageContaining("duplicate key x-scopes");
  }

  @Test
  void referenceThatDoesNotResolveFails() {
    OpenApiContract bait = contract.copy();
    node(bait, "/components/schemas/Envelope/properties/documents/items")
        .put("$ref", "#/components/schemas/Missing");

    assertThat(ContractStructure.problems(bait))
        .anyMatch(problem -> problem.startsWith("unresolved reference"));
  }

  @Test
  void invalidTypeFailsTheMetaSchema() {
    OpenApiContract bait = contract.copy();
    node(bait, "/components/schemas/Envelope/properties/status").put("type", "strin");

    assertThat(ContractStructure.problems(bait))
        .anyMatch(problem -> problem.startsWith("meta-schema:") && problem.contains("status"));
  }

  @Test
  void referenceToAFileOrARemoteUrlFails() {
    OpenApiContract file = contract.copy();
    node(file, "/components/schemas/Envelope/properties/documents/items")
        .put("$ref", "schemas.yaml#/Document");
    OpenApiContract remote = contract.copy();
    node(remote, "/components/schemas/Envelope/properties/documents/items")
        .put("$ref", "https://example.com/schemas/document.json");

    assertThat(ContractStructure.problems(file))
        .anyMatch(problem -> problem.startsWith("non-local reference"));
    assertThat(ContractStructure.problems(remote))
        .anyMatch(problem -> problem.startsWith("non-local reference"));
  }

  @Test
  void serverWithAHostFails() {
    OpenApiContract bait = contract.copy();
    ((ObjectNode) bait.root().path("servers").get(0)).put("url", "https://api.example.com/v1");
    OpenApiContract second = contract.copy();
    second.root().withArray("servers").addObject().put("url", "/v2");

    assertThat(ContractStructure.problems(bait)).anyMatch(problem -> problem.startsWith("servers"));
    assertThat(ContractStructure.problems(second))
        .anyMatch(problem -> problem.startsWith("servers"));
  }

  @Test
  void operationWithoutScopesOrWithAScopeOutsideTheListFails() {
    OpenApiContract missing = contract.copy();
    node(missing, "/paths/~1events~1{id}/get").remove("x-scopes");
    OpenApiContract outside = contract.copy();
    node(outside, "/paths/~1events~1{id}/get").putArray("x-scopes").add("events:read");

    assertThat(ContractStructure.problems(missing))
        .anyMatch(problem -> problem.contains("getEvent) has no x-scopes"));
    assertThat(ContractStructure.problems(outside))
        .anyMatch(problem -> problem.contains("scope outside the list"));
  }

  @Test
  void accountsManageWithoutTheOrganizationOnlyNoteFails() {
    OpenApiContract bait = contract.copy();
    node(bait, "/paths/~1accounts/get").put("description", "Lista as subcontas.");

    assertThat(ContractStructure.problems(bait))
        .anyMatch(problem -> problem.contains("listAccounts) uses accounts:manage"));
  }

  @Test
  void requiredOrMissingIdempotencyKeyFails() {
    OpenApiContract required = contract.copy();
    node(required, "/components/parameters/IdempotencyKey").put("required", true);
    OpenApiContract missing = contract.copy();
    node(missing, "/paths/~1accounts/post").remove("parameters");

    assertThat(ContractStructure.problems(required))
        .anyMatch(problem -> problem.contains("declares Idempotency-Key as required"));
    assertThat(ContractStructure.problems(missing))
        .anyMatch(
            problem -> problem.contains("createAccount) does not accept the Idempotency-Key"));
  }

  @Test
  void unknownAvailabilityMarkerFails() {
    OpenApiContract bait = contract.copy();
    node(bait, "/paths/~1events~1{id}/get").put("x-availability", "soon");

    assertThat(ContractStructure.problems(bait))
        .anyMatch(problem -> problem.contains("getEvent) has x-availability soon"));
  }

  @Test
  void operationOrResponseWithoutTheRequestIdFails() {
    OpenApiContract parameter = contract.copy();
    node(parameter, "/paths/~1usage").remove("parameters");
    OpenApiContract header = contract.copy();
    node(header, "/components/responses/NotFound/headers").remove("X-Request-Id");

    assertThat(ContractStructure.problems(parameter))
        .anyMatch(problem -> problem.contains("getUsage) does not accept X-Request-Id"));
    assertThat(ContractStructure.problems(header))
        .anyMatch(problem -> problem.contains("response 404 lacks X-Request-Id"));
  }

  @Test
  void pathVariableWithoutItsParameterFails() {
    OpenApiContract bait = contract.copy();
    ObjectNode paths = (ObjectNode) bait.root().path("paths");
    paths.set("/events/{event}", paths.remove("/events/{id}"));

    assertThat(ContractStructure.problems(bait))
        .anyMatch(problem -> problem.contains("path variables [event] but parameters [id]"));
  }

  @Test
  void implementedOperationWithoutARouteFails() {
    OpenApiContract bait = contract.copy();
    node(bait, "/paths/~1accounts~1{id}/get").remove("x-availability");

    assertThat(RouteConformance.divergences(bait, MvcRoutes.of(mapping)))
        .containsExactly(
            "implemented operation without a route: GET /v1/accounts/{id} (getAccount)");
  }

  static ObjectNode node(OpenApiContract contract, String pointer) {
    return (ObjectNode) contract.root().at(pointer);
  }

  /**
   * Contexto à parte com os controllers-isca e um autenticador de teste. Cada isca tem a sua
   * asserção.
   */
  @Nested
  @NestedTestConfiguration(EnclosingConfiguration.OVERRIDE)
  @SpringBootTest(properties = TestEnvironments.OUTSIDE_LOCAL_MODE)
  @ApiRole
  @Import({
    StubApiKeyAuthentication.class,
    UndocumentedRouteBait.class,
    EventBait.class,
    RenamedVariableBait.class,
    WildcardBait.class,
    EnvelopeSearchBait.class,
    UsageScopeBait.class,
    AnyMethodBait.class,
    TargetAccountBait.class,
    ListingFilterBait.class,
    ListingBait.class,
    UndeclaredListingBait.class,
    RequestParamListingBait.class
  })
  class Baits {

    private final OpenApiContract contract = OpenApiContract.load();

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping mapping;

    @Autowired private WebApplicationContext context;

    private MockMvc mvc;
    private List<String> divergences;

    @BeforeEach
    void setUp() {
      mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
      divergences = RouteConformance.divergences(contract, MvcRoutes.of(mapping));
    }

    @Test
    void newRouteWithoutAContractEntryFails() {
      assertThat(divergences)
          .anyMatch(d -> d.startsWith("route not in the contract: GET /v1/reports"));
    }

    @Test
    void extraMethodOnADocumentedPathFails() {
      assertThat(divergences)
          .anyMatch(d -> d.startsWith("route not in the contract: DELETE /v1/events/{id}"));
    }

    @Test
    void pathVariableWithAnotherNameFails() {
      assertThat(divergences)
          .anyMatch(d -> d.startsWith("route not in the contract: GET /v1/envelopes/{envelopeId}"));
    }

    @Test
    void wildcardMappingsUnderTheApiFail() {
      assertThat(divergences)
          .anyMatch(d -> d.startsWith("wildcard route under /v1: GET /v1/attachments/**"))
          .anyMatch(d -> d.startsWith("wildcard route under /v1: GET /v1/attachments/raw/{*path}"));
    }

    @Test
    void routeWithoutADeclaredMethodFails() {
      assertThat(divergences)
          .anyMatch(
              d -> d.startsWith("route without a declared method: * /v1/accounts/{id}/deactivate"));
    }

    @Test
    void plannedOperationWithARouteFails() {
      assertThat(divergences)
          .contains(
              "planned operation has a route: GET /v1/events/{id} (getEvent)",
              "planned operation has a route: GET /v1/envelopes (listEnvelopes)");
    }

    @Test
    void scopeOfTheControllerDifferentFromTheContractFails() {
      OpenApiContract implemented = contract.copy();
      node(implemented, "/paths/~1usage/get").remove("x-availability");

      assertThat(RouteConformance.divergences(implemented, MvcRoutes.of(mapping)))
          .anyMatch(d ->
              d.startsWith("scope of GET /v1/usage")
                  && d.contains("is envelopes:read but the contract declares [usage:read]"));
    }

    @Test
    void scopeInTheContractThatTheMethodDoesNotDeclareFails() {
      OpenApiContract bait = contract.copy();
      node(bait, "/paths/~1usage/get").remove("x-availability");
      node(bait, "/paths/~1usage/get").putArray("x-scopes").add("envelopes:read").add("usage:read");
      OpenApiContract matching = contract.copy();
      node(matching, "/paths/~1usage/get").remove("x-availability");
      node(matching, "/paths/~1usage/get").putArray("x-scopes").add("envelopes:read");

      assertThat(RouteConformance.divergences(bait, MvcRoutes.of(mapping)))
          .anyMatch(d -> d.startsWith("scope of GET /v1/usage"));
      assertThat(RouteConformance.divergences(matching, MvcRoutes.of(mapping)))
          .noneMatch(d -> d.contains("/v1/usage"));
    }

    @Test
    void targetAccountOfTheMethodDifferentFromTheContractFails() {
      OpenApiContract organization = contract.copy();
      node(organization, "/paths/~1accounts~1{id}/get").remove("x-availability");
      OpenApiContract business = contract.copy();
      node(business, "/paths/~1envelopes/get").remove("x-availability");

      assertThat(RouteConformance.divergences(organization, MvcRoutes.of(mapping)))
          .anyMatch(d ->
              d.startsWith("target account of GET /v1/accounts/{id}")
                  && d.contains("is required but the contract does not mark"));
      assertThat(RouteConformance.divergences(business, MvcRoutes.of(mapping)))
          .anyMatch(d ->
              d.startsWith("target account of GET /v1/envelopes")
                  && d.contains("is not required but the contract marks"));
    }

    @Test
    void listingThatAcceptsAParameterTheContractDoesNotHaveFails() {
      OpenApiContract implemented = contract.copy();
      node(implemented, "/paths/~1webhook-endpoints/get").remove("x-availability");

      assertThat(RouteConformance.divergences(implemented, MvcRoutes.of(mapping)))
          .anyMatch(d ->
              d.startsWith("query parameters of GET /v1/webhook-endpoints (ListingFilterBait")
                  && d.contains("are [account_id, cursor, limit, status]")
                  && d.contains("the contract declares [account_id, cursor, limit]"));
    }

    @Test
    void listingThatReadsAnUndeclaredRequestParamFails() {
      OpenApiContract implemented = contract.copy();
      node(implemented, "/paths/~1accounts/get").remove("x-availability");

      assertThat(RouteConformance.divergences(implemented, MvcRoutes.of(mapping)))
          .anyMatch(d ->
              d.startsWith("query parameters of GET /v1/accounts (RequestParamListingBait")
                  && d.contains("are [cursor, limit, status]"));
    }

    @Test
    void listingWithoutTheDeclarationFails() {
      OpenApiContract implemented = contract.copy();
      node(implemented, "/paths/~1credentials/get").remove("x-availability");

      assertThat(RouteConformance.divergences(implemented, MvcRoutes.of(mapping)))
          .anyMatch(d -> d.startsWith("listing without @Listing: GET /v1/credentials"));
    }

    @Test
    void listingThatMatchesTheContractHasNoDivergence() {
      OpenApiContract implemented = contract.copy();
      node(implemented, "/paths/~1webhook-endpoints~1{id}~1deliveries/get")
          .remove("x-availability");

      assertThat(RouteConformance.divergences(implemented, MvcRoutes.of(mapping)))
          .noneMatch(d -> d.contains("/v1/webhook-endpoints/{id}/deliveries"));
    }

    @Test
    void listingDeclaredOnAnOperationThatDoesNotListFails() {
      Route route =
          new Route(
              "GET",
              "/v1/events/{id}",
              "Bait.event",
              "envelopes:read",
              false,
              java.util.Set.of("limit", "cursor"),
              java.util.Set.of());

      assertThat(RouteConformance.queryDivergences(contract, contract.operation("getEvent"), route))
          .singleElement()
          .asString()
          .startsWith("listing declared on GET /v1/events/{id}");
    }

    @Test
    void trailingSlashAndExtensionAliasesAreNotFound() throws Exception {
      assertThat(call("/v1/envelopes?external_reference=r").getStatus()).isEqualTo(200);

      for (String alias :
          List.of(
              "/v1/envelopes/?external_reference=r", "/v1/envelopes.json?external_reference=r")) {
        MockHttpServletResponse response = call(alias);
        assertThat(response.getStatus()).as(alias).isEqualTo(404);
        assertThat(response.getContentAsString()).as(alias).contains("\"code\":\"not_found\"");
      }
    }

    @Test
    void responseWithAFieldOutsideTheContractFails() throws Exception {
      MockHttpServletResponse conforming = call("/v1/events/e1");
      MockHttpServletResponse extra = call("/v1/events/" + EventBait.EXTRA_FIELD_ID);

      assertThat(conforming.getStatus()).isEqualTo(200);
      assertThat(
              ContractResponses.problems(
                  contract, "getEvent", 200, conforming.getContentAsString()))
          .isEmpty();
      assertThat(ContractResponses.problems(contract, "getEvent", 200, extra.getContentAsString()))
          .anyMatch(problem -> problem.contains("internal_note"));
    }

    private MockHttpServletResponse call(String uri) throws Exception {
      return mvc.perform(get(uri).header("Authorization", StubApiKeyAuthentication.AUTHORIZATION))
          .andReturn()
          .getResponse();
    }
  }
}
