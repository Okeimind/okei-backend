package io.github.okeimind.api.contract;

import static io.github.okeimind.api.contract.OpenApiConformanceTest.node;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.api.contract.ContractCompatibility.Break;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * O contrato da árvore de trabalho contra o da versão de referência, e a tabela do que quebra e do
 * que não quebra quem já integra. Cada caso muda uma cópia do contrato real.
 */
class ContractCompatibilityTest {

  private static final OpenApiContract CONTRACT = OpenApiContract.load();

  private static final String GET_EVENT = "/paths/~1events~1{id}/get";
  private static final String LIST_ACCOUNTS = "/paths/~1accounts/get";
  private static final String LIST_ENVELOPES = "/paths/~1envelopes/get";
  private static final String CREATE_ENVELOPE = "/paths/~1envelopes/post";
  private static final String SCHEMAS = "/components/schemas/";
  private static final String ENVELOPE = SCHEMAS + "Envelope";
  private static final String CREATE = SCHEMAS + "EnvelopeCreate";
  private static final String LIMIT = "/components/parameters/Limit";

  @TempDir private Path temporary;

  /**
   * Uma mudança incompatível e uma parecida que passa.
   *
   * @param given o que o contrato real ainda não tem e o caso precisa, nos dois lados
   * @param expected uma das mudanças achadas, por inteiro
   * @param control a mudança parecida que não quebra
   */
  private record Case(
      String name,
      Consumer<OpenApiContract> given,
      Consumer<OpenApiContract> change,
      String expected,
      Consumer<OpenApiContract> control) {

    @Override
    public String toString() {
      return name;
    }
  }

  private static Case incompatible(
      String name,
      Consumer<OpenApiContract> change,
      String expected,
      Consumer<OpenApiContract> control) {
    return new Case(name, contract -> {}, change, expected, control);
  }

  static Stream<Case> incompatibleChanges() {
    return Stream.of(operations(), responses(), requests(), restrictions(), rest(), equivalences())
        .flatMap(cases -> cases);
  }

  private static Stream<Case> operations() {
    return Stream.of(
        incompatible(
            "operação removida",
            c -> node(c, "/paths/~1events~1{id}").remove("get"),
            "GET /v1/events/{id} (getEvent): the operation removed",
            c ->
                node(c, "/paths")
                    .putObject("/events")
                    .set("get", node(c, GET_EVENT).deepCopy().put("operationId", "listEvents"))),
        incompatible(
            "método alterado",
            c -> {
              ObjectNode path = node(c, "/paths/~1accounts~1{id}");
              path.set("put", path.remove("patch"));
            },
            "PATCH /v1/accounts/{id} (updateAccount): the operation removed",
            c -> node(c, "/paths/~1accounts~1{id}/patch").put("summary", "Outro resumo")),
        incompatible(
            "caminho alterado",
            c -> node(c, "/paths").set("/usages", node(c, "/paths").remove("/usage")),
            "GET /v1/usage (getUsage): the operation removed",
            c -> {
              ObjectNode usage = node(c, "/paths/~1usage").deepCopy();
              ((ObjectNode) usage.get("get")).put("operationId", "getUsages");
              node(c, "/paths").set("/usages", usage);
            }),
        incompatible(
            "outro caminho-base",
            c -> ((ObjectNode) c.root().at("/servers/0")).put("url", "/v2"),
            "servers changed",
            c -> ((ObjectNode) c.root().at("/servers/0")).put("description", "Produção")));
  }

  private static Stream<Case> responses() {
    return Stream.of(
        incompatible(
            "propriedade opcional removida da resposta",
            c -> node(c, ENVELOPE + "/properties").remove("signing_order"),
            "GET /v1/envelopes/{id} (getEnvelope): Envelope.signing_order removed from the response",
            c -> node(c, ENVELOPE + "/properties").putObject("subject").put("type", "string")),
        incompatible(
            "propriedade da resposta deixa de ser obrigatória",
            c -> removeText(array(c, ENVELOPE + "/required"), "status"),
            "GET /v1/envelopes/{id} (getEnvelope): Envelope.status is no longer required in the"
                + " response",
            c -> array(c, ENVELOPE + "/required").add("signing_order")),
        incompatible(
            "tipo de propriedade da resposta",
            c -> node(c, SCHEMAS + "Event/properties/sequence").put("type", "string"),
            "GET /v1/events/{id} (getEvent): Event.sequence type changed from [integer] to [string]",
            c -> node(c, SCHEMAS + "Event/properties/sequence").put("title", "Sequência")),
        incompatible(
            "formato de propriedade da resposta",
            c -> node(c, SCHEMAS + "SigningLinkReissued/properties/signing_url").remove("format"),
            "POST /v1/envelopes/{id}/signers/{signer_id}/reissue-link (reissueSigningLink):"
                + " SigningLinkReissued.signing_url format changed",
            c ->
                node(c, SCHEMAS + "SigningLinkReissued/properties/signing_url")
                    .put("example", "https://sign.example.com/s/x")),
        incompatible(
            "propriedade da resposta que passa a vir nula",
            c ->
                node(c, SCHEMAS + "Account/properties/name")
                    .putArray("type")
                    .add("string")
                    .add("null"),
            "GET /v1/accounts/{id} (getAccount): Account.name type changed from [string] to [null,"
                + " string]",
            c ->
                node(c, SCHEMAS + "AccountCreate/properties/name")
                    .putArray("type")
                    .add("null")
                    .add("string")),
        new Case(
            "valor novo em enum da resposta",
            c -> node(c, ENVELOPE + "/properties/status").putArray("enum").add("draft").add("sent"),
            c -> array(c, ENVELOPE + "/properties/status/enum").add("expired"),
            "GET /v1/envelopes/{id} (getEnvelope): Envelope.status may answer the new [\"expired\"]",
            c -> array(c, ENVELOPE + "/properties/status/enum").remove(1)),
        incompatible(
            "status de sucesso alterado",
            c -> {
              ObjectNode responses = node(c, CREATE_ENVELOPE + "/responses");
              responses.set("200", responses.remove("201"));
            },
            "POST /v1/envelopes (createEnvelope): the response 201 removed",
            c ->
                node(c, CREATE_ENVELOPE + "/responses")
                    .set("503", node(c, "/components/responses/Conflict").deepCopy())),
        incompatible(
            "status de sucesso a mais",
            c -> {
              ObjectNode responses = node(c, CREATE_ENVELOPE + "/responses");
              responses.set("202", responses.get("201").deepCopy());
            },
            "POST /v1/envelopes (createEnvelope): the response 202 added to the success statuses",
            c -> node(c, CREATE_ENVELOPE + "/responses/201").put("description", "Criado.")),
        incompatible(
            "X-Request-Id removido da resposta de erro",
            c -> node(c, "/components/responses/NotFound/headers").remove("X-Request-Id"),
            "GET /v1/events/{id} (getEvent): NotFound header X-Request-Id removed",
            c ->
                node(c, "/components/responses/NotFound/headers")
                    .putObject("X-Trace")
                    .putObject("schema")
                    .put("type", "string")),
        incompatible(
            "Retry-After removido do 429",
            c -> node(c, "/components/responses/TooManyRequests/headers").remove("Retry-After"),
            "GET /v1/events/{id} (getEvent): TooManyRequests header Retry-After removed",
            c -> node(c, "/components/headers/RetryAfter").put("description", "Espera.")),
        incompatible(
            "cabeçalho de limite restante removido da operação",
            c -> node(c, LIST_ENVELOPES + "/responses/200/headers").remove("X-RateLimit-Remaining"),
            "GET /v1/envelopes (listEnvelopes): the response 200 header X-RateLimit-Remaining"
                + " removed",
            c -> {
              ObjectNode headers = node(c, LIST_ENVELOPES + "/responses/200/headers");
              headers.set("x-ratelimit-remaining", headers.remove("X-RateLimit-Remaining"));
            }));
  }

  private static Stream<Case> requests() {
    return Stream.of(
        incompatible(
            "Idempotency-Key obrigatória",
            c -> node(c, "/components/parameters/IdempotencyKey").put("required", true),
            "POST /v1/envelopes (createEnvelope): IdempotencyKey became required",
            c -> node(c, "/components/parameters/IdempotencyKey").remove("required")),
        incompatible(
            "parâmetro que passa a obrigatório",
            c -> node(c, "/components/parameters/AccountId").put("required", true),
            "GET /v1/events/{id} (getEvent): AccountId became required",
            c -> node(c, "/components/parameters/ExternalReference").put("required", false)),
        incompatible(
            "parâmetro novo obrigatório",
            c -> parameter(c, "query", "region", true),
            "GET /v1/accounts (listAccounts): the parameter query region added as required",
            c -> parameter(c, "query", "region", false)),
        incompatible(
            "cabeçalho novo obrigatório",
            c -> parameter(c, "header", "X-Region", true),
            "GET /v1/accounts (listAccounts): the parameter header x-region added as required",
            c -> parameter(c, "header", "X-Region", false)),
        incompatible(
            "propriedade do pedido que passa a obrigatória",
            c -> array(c, CREATE + "/required").add("signing_order"),
            "POST /v1/envelopes (createEnvelope): EnvelopeCreate.signing_order became required in"
                + " the request",
            c -> removeText(array(c, SCHEMAS + "FileCreate/required"), "size_bytes")),
        incompatible(
            "propriedade nova obrigatória no pedido",
            c -> {
              node(c, SCHEMAS + "SignerInput/properties").putObject("locale").put("type", "string");
              array(c, SCHEMAS + "SignerInput/required").add("locale");
            },
            "POST /v1/envelopes (createEnvelope): SignerInput.locale became required in the request",
            c ->
                node(c, SCHEMAS + "SignerInput/properties")
                    .putObject("locale")
                    .put("type", "string")),
        incompatible(
            "propriedade do pedido removida",
            c -> node(c, SCHEMAS + "SignerInput/properties").remove("role"),
            "POST /v1/envelopes (createEnvelope): SignerInput.role removed from the request",
            c -> node(c, SCHEMAS + "SignerInput/properties/role").put("description", "Papel.")),
        incompatible(
            "parâmetro removido",
            c -> array(c, LIST_ENVELOPES + "/parameters").remove(3),
            "GET /v1/envelopes (listEnvelopes): the parameter query external_reference removed",
            c -> node(c, "/components/parameters/ExternalReference").put("description", "Filtro.")),
        incompatible(
            "parâmetro renomeado",
            c -> node(c, "/components/parameters/Cursor").put("name", "page_token"),
            "GET /v1/accounts (listAccounts): the parameter query cursor removed",
            c -> node(c, "/components/parameters/RequestId").put("name", "x-request-id")),
        new Case(
            "valor retirado de enum do pedido",
            c ->
                node(c, CREATE + "/properties/signing_order")
                    .putArray("enum")
                    .add("parallel")
                    .add("sequential"),
            c -> array(c, CREATE + "/properties/signing_order/enum").remove(1),
            "POST /v1/envelopes (createEnvelope): EnvelopeCreate.signing_order no longer accepts"
                + " [\"sequential\"]",
            c -> array(c, CREATE + "/properties/signing_order/enum").add("grouped")),
        incompatible(
            "campo livre do pedido que ganha lista fechada",
            c -> node(c, CREATE + "/properties/signing_order").putArray("enum").add("parallel"),
            "POST /v1/envelopes (createEnvelope): EnvelopeCreate.signing_order now accepts a closed"
                + " list of values",
            c -> node(c, SCHEMAS + "FileCreate/properties/content_type").remove("const")));
  }

  private static Stream<Case> restrictions() {
    return Stream.of(
        restriction("maxLength", 200, 100, 300),
        restriction("minLength", 2, 3, 1),
        restriction("maximum", 200, 100, 300),
        restriction("exclusiveMaximum", 200, 100, 300),
        restriction("minimum", 2, 3, 1),
        restriction("exclusiveMinimum", 2, 3, 1),
        restriction("maxItems", 200, 100, 300),
        restriction("minItems", 2, 3, 1),
        restriction("maxProperties", 200, 100, 300),
        restriction("minProperties", 2, 3, 1),
        new Case(
            "pattern do pedido",
            c -> node(c, "/components/parameters/Period/schema").put("pattern", "^[0-9-]+$"),
            c -> node(c, "/components/parameters/Period/schema").put("pattern", "^[0-9]+$"),
            "GET /v1/usage (getUsage): Period schema pattern is stricter",
            c -> node(c, "/components/parameters/Period/schema").remove("pattern")),
        incompatible(
            "restrição nova no pedido",
            c -> node(c, SCHEMAS + "AccountCreate/properties/name").put("maxLength", 200),
            "POST /v1/accounts (createAccount): AccountCreate.name maxLength is stricter",
            c -> node(c, SCHEMAS + "FileCreate/properties/size_bytes").remove("minimum")),
        incompatible(
            "padrão do limit",
            c -> node(c, LIMIT + "/schema").put("default", 50),
            "GET /v1/accounts (listAccounts): Limit schema default changed",
            c -> node(c, LIMIT).put("description", "Itens por página.")),
        incompatible(
            "máximo do limit",
            c -> node(c, LIMIT + "/schema").put("maximum", 50),
            "GET /v1/accounts (listAccounts): Limit schema maximum is stricter",
            c -> node(c, LIMIT + "/schema").put("maximum", 200)));
  }

  /** O valor dado, um mais estreito e um mais largo, num campo do pedido. */
  private static Case restriction(String keyword, int value, int narrower, int wider) {
    String field = SCHEMAS + "AccountCreate/properties/name";
    return new Case(
        keyword + " mais estreito",
        c -> node(c, field).put(keyword, value),
        c -> node(c, field).put(keyword, narrower),
        "POST /v1/accounts (createAccount): AccountCreate.name " + keyword + " is stricter",
        c -> node(c, field).put(keyword, wider));
  }

  private static Stream<Case> rest() {
    return Stream.of(
        incompatible(
            "escopo a mais",
            c -> array(c, GET_EVENT + "/x-scopes").add("envelopes:write"),
            "GET /v1/events/{id} (getEvent): x-scopes requires envelopes:write",
            c -> array(c, GET_EVENT + "/x-scopes").removeAll()),
        incompatible(
            "escopo trocado",
            c -> node(c, GET_EVENT).putArray("x-scopes").add("usage:read"),
            "GET /v1/events/{id} (getEvent): x-scopes requires usage:read",
            c -> node(c, GET_EVENT).remove("x-scopes")),
        incompatible(
            "código removido do catálogo",
            c -> array(c, SCHEMAS + "Error/x-error-codes").remove(0),
            "the error code bad_request with status 400 left the catalog",
            c ->
                array(c, SCHEMAS + "Error/x-error-codes")
                    .addObject()
                    .put("status", 410)
                    .put("code", "gone")),
        incompatible(
            "código com outro status",
            c -> ((ObjectNode) array(c, SCHEMAS + "Error/x-error-codes").get(1)).put("status", 422),
            "the error code invalid_cursor with status 400 left the catalog",
            c ->
                ((ObjectNode) array(c, SCHEMAS + "Error/x-error-codes").get(1))
                    .put("description", "Cursor inválido.")));
  }

  /** Mudanças de forma que não tiram nada de quem integra, cada uma com a parecida que tira. */
  private static Stream<Case> equivalences() {
    String order = CREATE + "/properties/signing_order";
    String create = "POST /v1/envelopes (createEnvelope): ";
    String envelope = "GET /v1/envelopes/{id} (getEnvelope): Envelope";
    String answered = ENVELOPE + "/properties/signing_order";
    Consumer<OpenApiContract> textOrInteger = members(order, "oneOf", "string", "integer");
    return Stream.of(
        new Case(
            "extensão nova na operação",
            c -> node(c, GET_EVENT).put("x-beta", true),
            c -> node(c, GET_EVENT).put("x-beta", false),
            "GET /v1/events/{id} (getEvent): x-beta changed, and no rule covers it",
            c -> node(c, GET_EVENT).put("x-internal", true)),
        new Case(
            "forma a mais de autenticar",
            c -> {},
            c -> node(c, GET_EVENT).putArray("security").addObject().putArray("other"),
            "GET /v1/events/{id} (getEvent): security changed",
            c -> {
              ArrayNode security = node(c, GET_EVENT).putArray("security");
              security.addObject().putArray("other");
              security.addObject().putArray("bearer");
            }),
        new Case(
            "operação com credencial que passa a aceitar pedido sem ela",
            c -> {},
            c -> {
              ArrayNode security = node(c, GET_EVENT).putArray("security");
              security.addObject().putArray("bearer");
              security.addObject();
            },
            "GET /v1/events/{id} (getEvent): security now accepts a request without a credential",
            c -> node(c, GET_EVENT).putArray("security").addObject().putArray("bearer")),
        new Case(
            "contrato inteiro que passa a aceitar pedido sem credencial",
            c -> {},
            c -> array(c, "/security").addObject(),
            "GET /v1/events/{id} (getEvent): security now accepts a request without a credential",
            c -> array(c, "/security").addObject().putArray("other")),
        new Case(
            "operação pública que passa a pedir credencial",
            c -> node(c, GET_EVENT).putArray("security"),
            c -> node(c, GET_EVENT).putArray("security").addObject().putArray("bearer"),
            "GET /v1/events/{id} (getEvent): security changed",
            c -> node(c, GET_EVENT).putArray("security").addObject()),
        new Case(
            "oneOf do pedido em outra ordem",
            textOrInteger,
            members(order, "oneOf", "integer", "boolean"),
            create + "EnvelopeCreate.signing_order oneOf no longer accepts one of its members",
            members(order, "oneOf", "integer", "string")),
        new Case(
            "oneOf do pedido com alternativa a mais",
            textOrInteger,
            members(order, "oneOf", "string", "integer", "number"),
            create
                + "EnvelopeCreate.signing_order oneOf has a new member that may match the same value"
                + " as another",
            members(order, "oneOf", "boolean", "string", "integer")),
        new Case(
            "oneOf do pedido que perde alternativa",
            textOrInteger,
            members(order, "oneOf", "string"),
            create + "EnvelopeCreate.signing_order oneOf no longer accepts one of its members",
            c -> {
              ObjectNode text = (ObjectNode) array(c, order + "/oneOf").remove(0);
              array(c, order + "/oneOf").add(text.put("description", "Texto."));
            }),
        new Case(
            "alternativa do pedido que muda de lugar e estreita",
            textOrInteger,
            c -> {
              ObjectNode text = (ObjectNode) array(c, order + "/oneOf").remove(0);
              array(c, order + "/oneOf").add(text.put("maxLength", 9));
            },
            create + "EnvelopeCreate.signing_order oneOf no longer accepts one of its members",
            members(order, "oneOf", "integer", "string")),
        new Case(
            "objetos do oneOf separados por um valor fixo",
            c -> kinds(c, order, "a", "b"),
            c -> kinds(c, order, "a", "b", "a"),
            create
                + "EnvelopeCreate.signing_order oneOf has a new member that may match the same value"
                + " as another",
            c -> kinds(c, order, "c", "b", "a")),
        new Case(
            "alternativas do pedido em outra ordem e com outro texto",
            c -> kinds(c, order, "a", "b"),
            c -> {
              kinds(c, order, "b", "c");
              array(c, order + "/oneOf").forEach(m -> ((ObjectNode) m).put("description", "Tipo."));
            },
            create + "EnvelopeCreate.signing_order oneOf no longer accepts one of its members",
            c -> {
              kinds(c, order, "b", "a");
              array(c, order + "/oneOf").forEach(m -> ((ObjectNode) m).put("description", "Tipo."));
            }),
        new Case(
            "anyOf do pedido, em que duas alternativas podem casar",
            members(order, "anyOf", "string", "integer"),
            members(order, "anyOf", "string"),
            create + "EnvelopeCreate.signing_order anyOf no longer accepts one of its members",
            members(order, "anyOf", "number", "integer", "string")),
        new Case(
            "oneOf da resposta em outra ordem",
            c -> kinds(c, answered, "a", "b"),
            c -> kinds(c, answered, "b", "c"),
            envelope + ".signing_order oneOf[0].kind may answer the new [\"c\"]",
            c -> kinds(c, answered, "b", "a")),
        new Case(
            "alternativas da resposta em outra ordem, com outro texto e mais estreitas",
            members(answered, "anyOf", "string", "integer"),
            c -> {
              members(answered, "anyOf", "integer", "string").accept(c);
              ((ObjectNode) array(c, answered + "/anyOf").get(0)).put("type", "number");
            },
            envelope + ".signing_order anyOf[1] type changed from [integer] to [number]",
            c -> {
              members(answered, "anyOf", "integer", "string").accept(c);
              array(c, answered + "/anyOf")
                  .forEach(m -> ((ObjectNode) m).put("description", "Ordem.").put("maximum", 9));
            }),
        new Case(
            "oneOf da resposta com alternativa a mais",
            members(ENVELOPE + "/properties/signing_order", "oneOf", "string", "integer"),
            members(ENVELOPE + "/properties/signing_order", "oneOf", "string", "integer", "null"),
            envelope + ".signing_order oneOf changed its members",
            c -> node(c, ENVELOPE + "/properties").putObject("subject").put("type", "string")),
        incompatible(
            "campos da resposta dentro de allOf",
            c -> {
              node(c, ENVELOPE + "/properties").remove("signing_order");
              wrap(c);
            },
            envelope + ".signing_order removed from the response",
            ContractCompatibilityTest::wrap),
        incompatible(
            "obrigatório da resposta que se perde no allOf",
            c -> {
              removeText(array(c, ENVELOPE + "/required"), "status");
              wrap(c);
            },
            envelope + ".status is no longer required in the response",
            c -> {
              wrap(c);
              array(c, ENVELOPE + "/allOf").addObject().putArray("required").add("signing_order");
            }),
        incompatible(
            "allOf com um trecho que contradiz o outro",
            c -> {
              wrap(c);
              ObjectNode extra = array(c, ENVELOPE + "/allOf").addObject();
              extra.putObject("properties").putObject("status").put("type", "integer");
            },
            envelope + ".id removed from the response",
            c -> {
              wrap(c);
              ObjectNode extra = array(c, ENVELOPE + "/allOf").addObject();
              extra.putObject("properties").putObject("subject").put("type", "string");
            }),
        incompatible(
            "allOf com um trecho que fecha o objeto para os campos do outro",
            c -> {
              wrap(c);
              ObjectNode extra = array(c, ENVELOPE + "/allOf").addObject();
              extra.put("additionalProperties", false);
            },
            envelope + ".id removed from the response",
            c -> {
              wrap(c);
              node(c, ENVELOPE).put("unevaluatedProperties", false);
            }));
  }

  /** Troca o esquema por alternativas de um tipo cada. */
  private static Consumer<OpenApiContract> members(String at, String key, String... types) {
    return contract -> {
      node(contract, at).removeAll();
      ArrayNode members = node(contract, at).putArray(key);
      for (String type : types) {
        members.addObject().put("type", type);
      }
    };
  }

  /** Troca o esquema por um {@code oneOf} de objetos, cada um com o {@code kind} fixo. */
  private static void kinds(OpenApiContract contract, String at, String... kinds) {
    node(contract, at).removeAll();
    ArrayNode members = node(contract, at).putArray("oneOf");
    for (String kind : kinds) {
      ObjectNode member = members.addObject().put("type", "object");
      member.putArray("required").add("kind");
      member.putObject("properties").putObject("kind").put("type", "string").put("const", kind);
    }
  }

  /** Passa o conteúdo de {@code Envelope} para dentro de um {@code allOf}. */
  private static void wrap(OpenApiContract contract) {
    ObjectNode schemas = node(contract, "/components/schemas");
    ObjectNode content = (ObjectNode) schemas.remove("Envelope");
    schemas.putObject("Envelope").putArray("allOf").add(content);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("incompatibleChanges")
  void incompatibleChangeIsFoundAndTheControlPasses(Case row) {
    OpenApiContract given = changed(CONTRACT, row.given());

    assertThat(breaks(given, changed(given, row.change()))).contains(row.expected());

    OpenApiContract control = changed(given, row.control());
    assertThat(control.root()).isNotEqualTo(given.root());
    assertThat(breaks(given, control)).isEmpty();
  }

  /** A lista fechada do que passa. Continua sendo mudança, e o changelog cobra a entrada. */
  static Stream<Case> compatibleChanges() {
    return Stream.of(
        compatible(
            "operação nova",
            c ->
                node(c, "/paths/~1usage")
                    .set(
                        "head",
                        node(c, "/paths/~1usage/get").deepCopy().put("operationId", "headUsage")),
            "headUsage"),
        compatible(
            "propriedade opcional nova na resposta",
            c -> node(c, ENVELOPE + "/properties").putObject("subject").put("type", "string"),
            "Envelope"),
        compatible(
            "propriedade opcional nova no pedido",
            c -> node(c, CREATE + "/properties").putObject("subject").put("type", "string"),
            "EnvelopeCreate"),
        compatible(
            "parâmetro opcional novo", c -> parameter(c, "query", "region", false), "listAccounts"),
        compatible(
            "código novo no catálogo",
            c ->
                array(c, SCHEMAS + "Error/x-error-codes")
                    .addObject()
                    .put("status", 410)
                    .put("code", "gone"),
            "Error"),
        compatible(
            "resposta de erro nova",
            c ->
                node(c, GET_EVENT + "/responses")
                    .putObject("409")
                    .put("$ref", "#/components/responses/Conflict"),
            "getEvent"),
        compatible(
            "escopo mais frouxo", c -> array(c, GET_EVENT + "/x-scopes").removeAll(), "getEvent"),
        compatible(
            "descrição da operação",
            c -> node(c, GET_EVENT).put("description", "Outro texto."),
            "getEvent"),
        compatible(
            "exemplo",
            c ->
                node(c, CREATE_ENVELOPE + "/requestBody/content/application~1json/example")
                    .put("signing_order", "sequential"),
            "createEnvelope"));
  }

  private static Case compatible(String name, Consumer<OpenApiContract> change, String changed) {
    return new Case(name, contract -> {}, change, changed, contract -> {});
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("compatibleChanges")
  void compatibleChangePassesAndStillCountsForTheChangelog(Case row) {
    OpenApiContract after = changed(CONTRACT, row.change());

    assertThat(breaks(CONTRACT, after)).isEmpty();
    assertThat(
            ResolvedContract.changedNames(
                new ResolvedContract(CONTRACT), new ResolvedContract(after)))
        .containsExactly(row.expected());
  }

  /** O que nenhuma regra conhece reprova: a dúvida aparece no build, e não no integrador. */
  static Stream<Case> changesWithoutARule() {
    return Stream.of(
        compatible(
            "campo desconhecido no esquema",
            c -> node(c, ENVELOPE + "/properties/status").put("contentEncoding", "base64"),
            "Envelope.status contentEncoding changed, and no rule covers it"),
        compatible(
            "conta-alvo nova, que tem regra própria",
            c -> node(c, GET_EVENT).put("x-target-account", "other"),
            "x-target-account added or changed"),
        compatible(
            "operationId trocado",
            c -> node(c, GET_EVENT).put("operationId", "readEvent"),
            "operationId changed, and no rule covers it"),
        compatible(
            "autenticação da operação",
            c -> node(c, GET_EVENT).putArray("security").addObject().putArray("other"),
            "security changed"),
        compatible(
            "esquema de autenticação",
            c -> node(c, "/components/securitySchemes/bearer").put("scheme", "basic"),
            "the security scheme bearer changed"),
        compatible(
            "operação que volta a planejada",
            c -> node(c, GET_EVENT).put("x-availability", "planned"),
            "x-availability went back to planned"),
        compatible(
            "conta-alvo que passa a obrigatória",
            c -> node(c, LIST_ACCOUNTS).put("x-target-account", "required"),
            "x-target-account added or changed"),
        compatible(
            "campos livres que deixam de vir",
            c -> node(c, SCHEMAS + "Event/properties/data").put("additionalProperties", false),
            "Event.data additionalProperties changed"),
        compatible(
            "tipo de conteúdo da resposta",
            c -> node(c, GET_EVENT + "/responses/200/content").remove("application/json"),
            "the response 200 application/json removed"),
        compatible(
            "corpo que passa a existir e é obrigatório",
            c ->
                node(c, "/paths/~1files~1{id}~1complete/post")
                    .putObject("requestBody")
                    .put("required", true),
            "the request body became required"),
        compatible(
            "corpo do pedido removido",
            c -> node(c, CREATE_ENVELOPE).remove("requestBody"),
            "the request body removed"),
        compatible(
            "resposta de erro removida",
            c -> node(c, GET_EVENT + "/responses").remove("404"),
            "the response 404 removed"),
        compatible(
            "restrição da resposta que alarga",
            c -> node(c, "/components/headers/RetryAfter/schema").remove("minimum"),
            "RetryAfter schema minimum is looser"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("changesWithoutARule")
  void changeOutsideTheTwoListsFails(Case row) {
    OpenApiContract given =
        changed(CONTRACT, c -> node(c, GET_EVENT).put("x-availability", "implemented"));

    assertThat(breaks(given, changed(given, row.change())))
        .anyMatch(text -> text.equals(row.expected()) || text.endsWith("): " + row.expected()));
  }

  // Documento resolvido

  /** O campo está num componente que três operações usam por referência. */
  @Test
  void aSharedComponentFailsOncePerOperationThatUsesIt() {
    OpenApiContract after = changed(CONTRACT, c -> node(c, ENVELOPE + "/properties").remove("id"));

    List<Break> breaks =
        ContractCompatibility.breaks(new ResolvedContract(CONTRACT), new ResolvedContract(after));

    assertThat(breaks)
        .extracting(Break::operation)
        .containsExactlyInAnyOrder(
            "GET /v1/envelopes (listEnvelopes)",
            "GET /v1/envelopes/{id} (getEnvelope)",
            "POST /v1/envelopes/{id}/cancel (cancelEnvelope)");
    assertThat(breaks).allSatisfy(found -> assertThat(found.names()).contains("Envelope"));
  }

  /** O trecho trazido por referência para dentro do {@code allOf} dá nome à mudança. */
  @Test
  void aComponentInsideAllOfIsNamed() {
    OpenApiContract given =
        changed(
            CONTRACT,
            c -> {
              node(c, "/components/schemas").set("Base", node(c, ENVELOPE).deepCopy());
              node(c, ENVELOPE).removeAll();
              node(c, ENVELOPE)
                  .putArray("allOf")
                  .addObject()
                  .put("$ref", "#/components/schemas/Base");
            });
    OpenApiContract after =
        changed(given, c -> node(c, SCHEMAS + "Base/properties").remove("signing_order"));

    assertThat(breaks(CONTRACT, given)).isEmpty();
    assertThat(
            ContractCompatibility.breaks(new ResolvedContract(given), new ResolvedContract(after)))
        .hasSize(3)
        .allSatisfy(found -> assertThat(found.names()).contains("Envelope", "Base"));
  }

  /** Sai o trecho do {@code allOf}: o nome dele só existe na referência, ou só no atual. */
  @Test
  void aComponentThatLeavesOrEntersAllOfIsNamed() {
    Consumer<OpenApiContract> extra =
        c -> {
          node(c, "/components/schemas").putObject("Extra").putArray("required").add("deadline");
          wrap(c);
          array(c, ENVELOPE + "/allOf").addObject().put("$ref", "#/components/schemas/Extra");
          ObjectNode create = node(c, "/components/schemas");
          ObjectNode content = (ObjectNode) create.remove("EnvelopeCreate");
          create.putObject("EnvelopeCreate").putArray("allOf").add(content);
        };
    OpenApiContract given = changed(CONTRACT, extra);
    OpenApiContract left = changed(given, c -> array(c, ENVELOPE + "/allOf").remove(1));
    OpenApiContract entered =
        changed(
            given,
            c -> array(c, CREATE + "/allOf").addObject().put("$ref", "#/components/schemas/Extra"));

    for (OpenApiContract after : List.of(left, entered)) {
      assertThat(
              ContractCompatibility.breaks(
                  new ResolvedContract(given), new ResolvedContract(after)))
          .isNotEmpty()
          .allSatisfy(found -> assertThat(found.names()).contains("Extra"));
    }
  }

  /** O esquema de erro aparece em várias respostas da mesma operação e conta uma vez. */
  @Test
  void aComponentUsedTwiceByAnOperationFailsOnce() {
    OpenApiContract after =
        changed(CONTRACT, c -> node(c, SCHEMAS + "Error/properties").remove("request_id"));

    assertThat(breaks(CONTRACT, after)).hasSize(CONTRACT.operations().size());
  }

  @Test
  void theOrderOfTheKeysTheCommentsAndTheReferenceItselfAreNotChanges() {
    OpenApiContract reordered =
        changed(
            CONTRACT,
            c -> {
              ObjectNode paths = node(c, "/paths");
              paths.set("/files", paths.remove("/files"));
              ObjectNode schema = node(c, ENVELOPE);
              schema.set("type", schema.remove("type"));
            });
    OpenApiContract commented =
        OpenApiContract.parse(
            "# comentário\n" + CONTRACT.text().replace("\npaths:\n", "\n\n# outro\npaths:\n\n"));
    OpenApiContract inlined =
        changed(
            CONTRACT,
            c -> {
              ArrayNode parameters = array(c, LIST_ACCOUNTS + "/parameters");
              for (int i = 0; i < parameters.size(); i++) {
                parameters.set(i, c.resolve(parameters.get(i)).deepCopy());
              }
            });

    assertThat(inlined.root()).isNotEqualTo(CONTRACT.root());
    for (OpenApiContract after : List.of(reordered, commented, inlined)) {
      assertThat(breaks(CONTRACT, after)).isEmpty();
      assertThat(
              ResolvedContract.changedNames(
                  new ResolvedContract(CONTRACT), new ResolvedContract(after)))
          .isEmpty();
    }
  }

  @Test
  void aComponentThatContainsItselfIsCompared() {
    OpenApiContract given =
        changed(
            CONTRACT,
            c ->
                node(c, ENVELOPE + "/properties")
                    .putObject("parent")
                    .put("$ref", "#/components/schemas/Envelope"));
    OpenApiContract after = changed(given, c -> node(c, ENVELOPE + "/properties").remove("id"));

    assertThat(breaks(given, given)).isEmpty();
    assertThat(breaks(given, after))
        .contains("GET /v1/envelopes/{id} (getEnvelope): Envelope.id removed from the response");
  }

  // Leitura do YAML

  @Test
  void aRepeatedKeyInTheContractFails() {
    String repeated =
        CONTRACT
            .text()
            .replace(
                "      operationId: getEvent\n",
                "      operationId: getEvent\n      operationId: readEvent\n");

    assertThat(repeated).isNotEqualTo(CONTRACT.text());
    assertThatThrownBy(() -> OpenApiContract.parse(repeated))
        .hasMessageContaining("duplicate key operationId");
  }

  /** Nove níveis de dez aliases dariam um bilhão de textos se alguém os abrisse. */
  @Test
  void tooManyAliasesFailInsteadOfTakingTheMemory() {
    StringBuilder bomb = new StringBuilder(CONTRACT.text()).append("x-0: &a0 [x]\n");
    for (int level = 1; level <= 9; level++) {
      String alias = "*a" + (level - 1);
      bomb.append("x-" + level + ": &a" + level + " [")
          .append(String.join(", ", Collections.nCopies(10, alias)))
          .append("]\n");
    }

    assertThatThrownBy(() -> OpenApiContract.parse(bomb.toString()))
        .hasMessageContaining(
            "Number of aliases for non-scalar nodes exceeds the specified max=50");
  }

  @Test
  void aSingleAliasFailsBecauseTheReaderWouldTakeItAsText() {
    String alias = CONTRACT.text() + "x-a: &a [x]\nx-b: *a\n";

    assertThatThrownBy(() -> OpenApiContract.parse(alias)).hasMessageContaining("use $ref");
  }

  // Contra a referência

  /** O contrato da árvore de trabalho contra a referência configurada, no repositório real. */
  @Test
  void theContractIsCompatibleWithTheReference() {
    ContractHistory history =
        ContractHistory.read(
            OpenApiContract.repositoryRoot(), ContractBaseline.reference(System.getProperties()));

    System.out.println(history.description());

    assertThat(history.undeclaredBreaks())
        .as("incompatible changes; docs/dev/api.md says how to register one")
        .isEmpty();
  }

  @Test
  void aBreakPassesOnlyWithTheLineThatNamesItAndTheNotice() throws Exception {
    assertThat(undeclared("- Removido: `Envelope` perde o `signing_order`.")).isNotZero();
    assertThat(undeclared("- Incompatível: `Envelope` perde o `signing_order`.")).isNotZero();
    assertThat(
            undeclared(
                "- Incompatível: `getUsage` perde um campo.", "  Aviso ao integrador: 2026-12-24"))
        .isNotZero();
    assertThat(
            undeclared(
                "- Incompatível: `Envelope` perde o `signing_order`.",
                "  Aviso ao integrador: 2026-12-24"))
        .isZero();
    assertThat(
            undeclared(
                "- Incompatível: `listEnvelopes`, `getEnvelope` e `cancelEnvelope` perdem o",
                "  `signing_order`.",
                "  Aviso ao integrador: 2026-12-24"))
        .isZero();
  }

  /** O aviso de uma linha não vale para a outra, nem o de uma entrada que já estava lá. */
  @Test
  void theNoticeCoversOnlyItsOwnLineAndOnlyWhenItIsNew() throws Exception {
    assertThat(
            undeclared(
                "- Incompatível: `Envelope` perde o `signing_order`.",
                "- Incompatível: `getUsage` muda.",
                "  Aviso ao integrador: 2026-12-24"))
        .isNotZero();

    ContractRepository repository = repository("old");
    repository.addEntry(
        "- Incompatível: `Envelope` perde outro campo.", "  Aviso ao integrador: 2026-12-24");
    repository.commit();
    repository.change(c -> node(c, ENVELOPE + "/properties").remove("signing_order"));

    assertThat(repository.against("main").undeclaredBreaks()).hasSize(3);
  }

  /** Quantas quebras sobram depois da entrada, com um campo de {@code Envelope} removido. */
  private int undeclared(String... entry) throws Exception {
    ContractRepository repository = repository("r" + String.join("", entry).hashCode());
    repository.change(c -> node(c, ENVELOPE + "/properties").remove("signing_order"));
    repository.addEntry(entry);
    assertThat(Changelog.parse(changelog(repository)).problems()).isEmpty();
    return repository.against("main").undeclaredBreaks().size();
  }

  private ContractRepository repository(String name) throws Exception {
    return ContractRepository.create(Files.createDirectory(temporary.resolve(name)));
  }

  private static String changelog(ContractRepository repository) throws Exception {
    return Files.readString(repository.dir().resolve(Changelog.LOCATION));
  }

  // Apoio

  private static List<String> breaks(OpenApiContract before, OpenApiContract after) {
    return ContractCompatibility.breaks(new ResolvedContract(before), new ResolvedContract(after))
        .stream()
        .map(Break::toString)
        .toList();
  }

  private static OpenApiContract changed(
      OpenApiContract contract, Consumer<OpenApiContract> change) {
    OpenApiContract copy = contract.copy();
    change.accept(copy);
    return copy;
  }

  private static ArrayNode array(OpenApiContract contract, String pointer) {
    return (ArrayNode) contract.root().at(pointer);
  }

  private static void parameter(
      OpenApiContract contract, String in, String name, boolean required) {
    array(contract, LIST_ACCOUNTS + "/parameters")
        .addObject()
        .put("name", name)
        .put("in", in)
        .put("required", required)
        .putObject("schema")
        .put("type", "string");
  }

  private static void removeText(ArrayNode array, String text) {
    for (int i = 0; i < array.size(); i++) {
      if (array.get(i).asString().equals(text)) {
        array.remove(i);
        return;
      }
    }
    throw new IllegalArgumentException("no " + text);
  }
}
