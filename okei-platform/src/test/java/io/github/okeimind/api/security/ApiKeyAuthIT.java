package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static io.github.okeimind.api.security.ApiHttp.bodyWithoutRequestId;
import static io.github.okeimind.api.security.ApiHttp.headersWithoutRequestId;
import static io.github.okeimind.api.security.ApiHttp.json;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.security.ApiTestConfiguration.ContextProbe;
import io.github.okeimind.db.CredentialFixtures.Credential;
import io.github.okeimind.iam.GeneratedApiKey;
import io.github.okeimind.iam.internal.SecureApiKeyGenerator;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * Autenticação por chave de API pela cadeia real, contra o banco com as migrações: formato,
 * comparação, respostas 401, 403 e 404 sem distinção entre os casos de cada uma, organização e
 * conta desativadas, escopo de API por método, conta-alvo, produção contra sandbox e o contexto da
 * requisição num Tomcat de uma thread.
 */
class ApiKeyAuthIT extends ApiTestBase {

  private static final SecureApiKeyGenerator KEYS = new SecureApiKeyGenerator();

  /** Rota da organização do controller de teste. */
  private static final String ORGANIZATION_BAITS = "/v1/test/organization/baits";

  @Autowired ContextProbe probe;

  // Formato da chave e anti-enumeração

  @Test
  void everyInvalidCredentialGetsTheSameUnauthorizedResponseByteForByte() {
    Credential x1 = f.x1Key;
    GeneratedApiKey unknown = KEYS.generate("production");
    GeneratedApiKey other = KEYS.generate("production");
    String secretOfOther = other.key().reveal().substring(other.key().reveal().indexOf('.') + 1);
    String swappedToTest = x1.key().replaceFirst("^ak_live_", "ak_test_");
    String swappedToLive = f.x3SandboxKey.key().replaceFirst("^ak_test_", "ak_live_");

    Map<String, HttpResponse<String>> responses = new LinkedHashMap<>();
    responses.put("no header", http.get("/v1/test/baits", null));
    responses.put("empty", http.get("/v1/test/baits", ""));
    responses.put("other scheme", http.get("/v1/test/baits", "Basic " + x1.key()));
    responses.put("no scheme", http.get("/v1/test/baits", x1.key()));
    responses.put("two dots", http.get("/v1/test/baits", bearer(x1) + ".x"));
    responses.put("no dot", http.get("/v1/test/baits", bearer(x1).replace(".", "")));
    responses.put("empty secret", http.get("/v1/test/baits", "Bearer ak_live_" + x1.keyId() + "."));
    responses.put(
        "unknown prefix", http.get("/v1/test/baits", bearer(x1).replace("ak_live_", "ak_prod_")));
    responses.put(
        "out of the alphabet",
        http.get("/v1/test/baits", bearer(x1).replace(x1.keyId(), x1.keyId().toUpperCase())));
    responses.put("space inside", http.get("/v1/test/baits", bearer(x1).replace(".", " .")));
    responses.put("too long", http.get("/v1/test/baits", bearer(x1) + "A".repeat(4_000)));
    responses.put(
        "two credentials", http.get("/v1/test/baits", bearer(x1) + ", " + bearer(f.x2Key)));
    responses.put("unknown key id", http.get("/v1/test/baits", "Bearer " + unknown.key().reveal()));
    responses.put(
        "wrong secret",
        http.get("/v1/test/baits", "Bearer ak_live_" + x1.keyId() + "." + secretOfOther));
    responses.put("expired", http.get("/v1/test/baits", bearer(f.x1Expired)));
    responses.put("revoked", http.get("/v1/test/baits", bearer(f.x1Revoked)));
    responses.put(
        "production key with the sandbox prefix",
        http.get("/v1/test/baits", "Bearer " + swappedToTest));
    responses.put(
        "sandbox key with the production prefix",
        http.get("/v1/test/baits", "Bearer " + swappedToLive));
    responses.put(
        "key in the query string",
        http.get(
            "/v1/test/baits?api_key=" + enc(x1.key()) + "&access_token=" + enc(x1.key()), null));
    responses.put(
        "key in the body",
        http.post(
            "/v1/test/echo",
            null,
            "{\"api_key\": \"" + x1.key() + "\", \"authorization\": \"" + bearer(x1) + "\"}"));
    responses.put("unknown route without credential", http.get("/v1/does-not-exist", null));
    responses.put(
        "unknown route with an invalid credential",
        http.get("/v1/does-not-exist", bearer(f.x1Revoked)));

    HttpResponse<String> reference = responses.get("no header");
    assertThat(reference.statusCode()).isEqualTo(401);
    assertThat(reference.headers().firstValue("WWW-Authenticate")).contains("Bearer");
    assertThat(json(reference).get("error").get("code").asString()).isEqualTo("unauthorized");
    responses.forEach((name, response) -> {
      assertThat(response.statusCode()).as(name).isEqualTo(401);
      assertThat(bodyWithoutRequestId(response))
          .as(name)
          .isEqualTo(bodyWithoutRequestId(reference));
      assertThat(headersWithoutRequestId(response))
          .as(name)
          .isEqualTo(headersWithoutRequestId(reference));
      assertThat(response.body()).as(name).doesNotContain(x1.keyId());
    });
  }

  @Test
  void repeatedAuthorizationHeaderIsRefusedLikeAnInvalidKey() {
    String reference = withoutVaryingLines(http.raw("GET", "/v1/test/baits"));
    assertThat(reference).startsWith("HTTP/1.1 401 ");
    for (String[] headers :
        List.of(
            new String[] {"Authorization: " + bearer(f.x1Key), "Authorization: " + bearer(f.x1Key)},
            new String[] {"Authorization: " + bearer(f.x1Key), "Authorization: " + bearer(f.x2Key)},
            new String[] {
              "Authorization: " + bearer(f.x1Key), "authorization: " + bearer(f.x1Key)
            })) {
      assertThat(withoutVaryingLines(http.raw("GET", "/v1/test/baits", headers)))
          .isEqualTo(reference);
    }
  }

  /**
   * Quebra de linha dentro da chave: o Tomcat recusa a requisição ou corta o cabeçalho na quebra, e
   * a chave cortada não autentica. (O cabeçalho dobrado em duas linhas, com espaço no começo da
   * segunda, é desdobrado pelo Tomcat num valor válido, como a RFC 9112 permite.)
   */
  @Test
  void lineBreakInsideTheKeyNeverAuthenticates() {
    String key = f.x1Key.key();
    for (String lineBreak : List.of("\n", "\r", "\r\n")) {
      String response =
          http.raw(
              "GET",
              "/v1/test/baits",
              "Authorization: Bearer " + key.substring(0, 40) + lineBreak + key.substring(40));

      assertThat(response).as("%s", lineBreak.length()).matches("(?s)HTTP/1\\.1 40[01] .*");
      assertThat(response).doesNotContain(f.x1Key.keyId());
    }
  }

  @Test
  void malformedKeysNeverReachTheDatabase() {
    recording().clear();

    http.get("/v1/test/baits", "Bearer ak_live_" + f.x1Key.keyId() + ".");
    http.get("/v1/test/baits", bearer(f.x1Key).replace("ak_live_", "ak_prod_"));
    http.get("/v1/test/baits", null);

    assertThat(recording().statements()).noneMatch(sql -> sql.contains("resolve_credential"));
  }

  // Respostas e isolamento

  @Test
  void validKeySeesOnlyItsOwnAccount() {
    HttpResponse<String> response = http.get("/v1/test/baits", bearer(f.x1Key));

    assertThat(response.statusCode()).isEqualTo(200);
    JsonNode body = json(response);
    assertOnlyX1(labels(body));
    assertThat(body.get("credential").asString()).isEqualTo(f.x1Key.id().toString());
    assertThat(body.get("level").asString()).isEqualTo("ACCOUNT");
    assertThat(body.get("account").asString()).isEqualTo(f.x1.toString());
    assertThat(body.get("on_behalf_of").asString()).isEmpty();
  }

  @Test
  void resourceOfASiblingAccountOtherOrganizationOrOtherEnvironmentIsNotFound() {
    assertThat(http.get("/v1/test/baits/x1-a", bearer(f.x1Key)).statusCode()).isEqualTo(200);

    List<HttpResponse<String>> notFound =
        List.of(
            http.get("/v1/test/baits/x2", bearer(f.x1Key)),
            http.get("/v1/test/baits/y1", bearer(f.x1Key)),
            http.get("/v1/test/baits/x3-sandbox", bearer(f.x1Key)),
            http.get("/v1/test/baits/x1-a", bearer(f.x2Key)),
            http.get("/v1/test/baits/does-not-exist", bearer(f.x1Key)));
    for (HttpResponse<String> response : notFound) {
      assertThat(response.statusCode()).isEqualTo(404);
      assertThat(bodyWithoutRequestId(response)).isEqualTo(bodyWithoutRequestId(notFound.get(0)));
    }
  }

  @Test
  void deactivatedAccountIsForbiddenWithAValidKey() {
    HttpResponse<String> read = http.get("/v1/test/baits", bearer(f.xOffKey));
    HttpResponse<String> write = http.post("/v1/test/baits", bearer(f.xOffKey), "{}");

    assertThat(read.statusCode()).isEqualTo(403);
    assertThat(write.statusCode()).isEqualTo(403);
    assertThat(json(read).get("error").get("code").asString()).isEqualTo("forbidden");
    assertThat(read.headers().firstValue("WWW-Authenticate")).isEmpty();
    assertThat(bodyWithoutRequestId(write)).isEqualTo(bodyWithoutRequestId(read));
  }

  @Test
  void productionKeyDoesNotSeeSandboxAndSandboxKeyDoesNotSeeProduction() {
    assertThat(http.get("/v1/test/baits/x3-sandbox", bearer(f.x1Key)).statusCode()).isEqualTo(404);
    assertThat(http.get("/v1/test/baits/x1-a", bearer(f.x3SandboxKey)).statusCode()).isEqualTo(404);
    assertThat(labels(json(http.get("/v1/test/baits", bearer(f.x3SandboxKey)))))
        .containsExactly("x3-sandbox");
    assertThat(labels(json(http.get(ORGANIZATION_BAITS, bearer(f.xOrgSandboxKey)))))
        .containsExactly("x3-sandbox");
    assertThat(http.get(onBehalf(f.x1, "/baits"), bearer(f.xOrgSandboxKey)).statusCode())
        .isEqualTo(404);
    assertThat(http.get(onBehalf(f.x3Sandbox, "/baits"), bearer(f.xOrgKey)).statusCode())
        .isEqualTo(404);
  }

  // Organização desativada

  @Test
  void deactivatedOrganizationForbidsEveryCredentialOfItOnReadAndWrite() throws Exception {
    passTheCache();
    assertThat(http.get("/v1/test/baits", bearer(f.z1Key)).statusCode()).isEqualTo(200);
    db.setOrganizationStatus(f.orgZ, "deactivated");
    try {
      passTheCache();
      Map<String, Credential> credentials = new LinkedHashMap<>();
      credentials.put("account in production", f.z1Key);
      credentials.put("account in the sandbox", f.z2SandboxKey);
      credentials.put("organization in production", f.zOrgKey);
      credentials.put("organization in the sandbox", f.zOrgSandboxKey);
      List<String> paths = new ArrayList<>();
      for (Map.Entry<String, Credential> entry : credentials.entrySet()) {
        Credential credential = entry.getValue();
        UUID target = credential.environment().equals("sandbox") ? f.z2Sandbox : f.z1;
        for (String path : List.of("/v1/test/baits", onBehalf(target, "/baits"))) {
          paths.add(entry.getKey() + " " + path);
          assertThat(http.get(path, bearer(credential)).statusCode())
              .as(entry.getKey() + " GET " + path)
              .isEqualTo(403);
          assertThat(http.post(path, bearer(credential), "{\"label\": \"z-write\"}").statusCode())
              .as(entry.getKey() + " POST " + path)
              .isEqualTo(403);
        }
      }
      assertThat(paths).hasSize(8);
      assertThat(http.get("/v1/test/baits", bearer(f.z1Revoked)).statusCode()).isEqualTo(401);
      assertThat(http.get("/v1/test/baits", bearer(f.z1Expired)).statusCode()).isEqualTo(401);
      assertThat(db.baitLabels(f.z1)).containsExactly("z1");
    } finally {
      db.setOrganizationStatus(f.orgZ, "active");
    }
    passTheCache();
    assertThat(http.get("/v1/test/baits", bearer(f.z1Key)).statusCode()).isEqualTo(200);
    assertThat(http.get(onBehalf(f.z2Sandbox, "/baits"), bearer(f.zOrgSandboxKey)).statusCode())
        .isEqualTo(200);
  }

  // Escopo de API por método

  @Test
  void missingApiScopeIsForbiddenBeforeTheMethodBodyRuns() {
    int before = ApiTestController.BODY_CALLS.get();

    HttpResponse<String> write = http.post("/v1/test/baits", bearer(f.x1ReadOnly), "{}");
    HttpResponse<String> webhooks = http.get("/v1/test/webhooks", bearer(f.x1Key));
    HttpResponse<String> organizationOnly = http.get("/v1/test/accounts", bearer(f.x1Key));

    for (HttpResponse<String> response : List.of(write, webhooks, organizationOnly)) {
      assertThat(response.statusCode()).isEqualTo(403);
      assertThat(json(response).get("error").get("code").asString()).isEqualTo("forbidden");
      assertThat(json(response).get("request_id").asString())
          .isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
    }
    assertThat(ApiTestController.BODY_CALLS.get()).isEqualTo(before);
    assertThat(http.get("/v1/test/baits", bearer(f.x1ReadOnly)).statusCode()).isEqualTo(200);
  }

  @Test
  void accountCredentialWithAccountsManageForcedIntoTheDatabaseIsStillForbidden() {
    assertThat(http.get("/v1/test/accounts", bearer(f.x1WithAccountsManage)).statusCode())
        .isEqualTo(403);
    assertThat(http.get("/v1/test/accounts", bearer(f.xOrgKey)).statusCode()).isEqualTo(200);
  }

  // Conta-alvo

  @Test
  void organizationCredentialWithTargetRunsInTheAccountScopeOfTheTarget() {
    HttpResponse<String> response = http.get(onBehalf(f.x1, "/baits"), bearer(f.xOrgKey));

    assertThat(response.statusCode()).isEqualTo(200);
    JsonNode body = json(response);
    assertOnlyX1(labels(body));
    assertThat(body.get("credential").asString()).isEqualTo(f.xOrgKey.id().toString());
    assertThat(body.get("level").asString()).isEqualTo("ACCOUNT");
    assertThat(body.get("account").asString()).isEqualTo(f.x1.toString());
    assertThat(body.get("on_behalf_of").asString()).isEqualTo(f.x1.toString());
  }

  @Test
  void organizationCredentialWithoutTargetRunsInTheOrgScopeOnAnOrganizationRoute() {
    JsonNode body = json(http.get(ORGANIZATION_BAITS, bearer(f.xOrgKey)));

    assertThat(body.get("level").asString()).isEqualTo("ORG");
    assertThat(labels(body))
        .contains("x-off", "x1-a", "x1-b", "x2")
        .allMatch(label -> label.startsWith("x") && !label.startsWith("x3"));
  }

  @Test
  void siblingResourceWithTheTargetIsNotFound() {
    assertThat(http.get(onBehalf(f.x1, "/baits/x2"), bearer(f.xOrgKey)).statusCode())
        .isEqualTo(404);
    assertThat(http.get(onBehalf(f.x1, "/baits/x1-a"), bearer(f.xOrgKey)).statusCode())
        .isEqualTo(200);
  }

  @Test
  void targetOfAnotherOrganizationEnvironmentOrNonexistentIsTheSameNotFound() throws Exception {
    Map<String, HttpResponse<String>> responses = new LinkedHashMap<>();
    responses.put("other organization", http.get(onBehalf(f.y1, "/baits"), bearer(f.xOrgKey)));
    responses.put(
        "other environment", http.get(onBehalf(f.x3Sandbox, "/baits"), bearer(f.xOrgKey)));
    responses.put(
        "nonexistent", http.get(onBehalf(UUID.randomUUID(), "/baits"), bearer(f.xOrgKey)));
    responses.put(
        "account credential naming a sibling", http.get(onBehalf(f.x2, "/baits"), bearer(f.x1Key)));
    responses.put(
        "account credential naming another organization",
        http.get(onBehalf(f.y1, "/baits"), bearer(f.x1Key)));
    responses.put(
        "write on another organization",
        http.post(onBehalf(f.y1, "/baits"), bearer(f.xOrgKey), "{}"));

    HttpResponse<String> reference = responses.get("nonexistent");
    assertThat(reference.statusCode()).isEqualTo(404);
    assertThat(json(reference).get("error").get("code").asString()).isEqualTo("not_found");
    responses.forEach((name, response) -> {
      assertThat(response.statusCode()).as(name).isEqualTo(404);
      assertThat(bodyWithoutRequestId(response))
          .as(name)
          .isEqualTo(bodyWithoutRequestId(reference));
      assertThat(headersWithoutRequestId(response))
          .as(name)
          .isEqualTo(headersWithoutRequestId(reference));
    });
    assertThat(db.baitLabels(f.y1)).containsExactly("y1");
  }

  @Test
  void deactivatedTargetIsForbidden() {
    assertThat(http.get(onBehalf(f.xOff, "/baits"), bearer(f.xOrgKey)).statusCode()).isEqualTo(403);
  }

  @Test
  void accountCredentialNamingItsOwnAccountRunsInItsOwnScope() {
    JsonNode body = json(http.get(onBehalf(f.x1, "/baits"), bearer(f.x1Key)));

    assertOnlyX1(labels(body));
    assertThat(body.get("on_behalf_of").asString()).isEmpty();
  }

  @Test
  void writeWithTheTargetLandsInTheTargetAccount() throws Exception {
    HttpResponse<String> response =
        http.post(onBehalf(f.x2, "/baits"), bearer(f.xOrgKey), "{\"label\": \"x2-written\"}");

    assertThat(response.statusCode()).isEqualTo(201);
    assertThat(db.baitLabels(f.x2)).contains("x2-written");
    assertThat(db.baitLabels(f.x1)).doesNotContain("x2-written");
  }

  @Test
  void headersParametersAndBodyDoNotChooseEnvironmentOrganizationOrActor() {
    Map<String, String> forged = new LinkedHashMap<>();
    forged.put("Authorization", bearer(f.x1Key));
    forged.put("X-Environment", "sandbox");
    forged.put("X-Okei-Environment", "sandbox");
    forged.put("X-Organization-Id", f.orgY.toString());
    forged.put("X-Account-Id", f.y1.toString());
    forged.put("X-Actor", f.yOrgKey.id().toString());
    forged.put("X-On-Behalf-Of", f.x2.toString());
    forged.put("Content-Type", "application/json");
    String query =
        "?environment=sandbox&organization_id="
            + f.orgY
            + "&account="
            + f.y1
            + "&actor="
            + f.yOrgKey.id()
            + "&on_behalf_of="
            + f.x2;
    String body =
        "{\"label\": \"x1-forged\", \"environment\": \"sandbox\", \"organization_id\": \""
            + f.orgY
            + "\", \"account_id\": \""
            + f.y1
            + "\", \"actor\": \""
            + f.yOrgKey.id()
            + "\"}";

    for (HttpResponse<String> response :
        List.of(
            http.send("GET", "/v1/test/baits" + query, forged, null),
            http.send("POST", "/v1/test/baits" + query, forged, body))) {
      JsonNode result = json(response);
      assertThat(response.statusCode()).isIn(200, 201);
      assertThat(result.get("credential").asString()).isEqualTo(f.x1Key.id().toString());
      assertThat(result.get("environment").asString()).isEqualTo("production");
      assertThat(result.get("organization").asString()).isEqualTo(f.orgX.toString());
      assertThat(result.get("account").asString()).isEqualTo(f.x1.toString());
      assertThat(result.get("on_behalf_of").asString()).isEmpty();
    }
  }

  // Conta-alvo pelo parâmetro account_id

  @Test
  void organizationCredentialWithoutTargetOnABusinessRouteIsRefusedNamingAccountId()
      throws Exception {
    int before = ApiTestController.BODY_CALLS.get();
    recording().clear();

    List<HttpResponse<String>> responses =
        List.of(
            http.get("/v1/test/baits", bearer(f.xOrgKey)),
            http.get("/v1/test/baits/x1-a", bearer(f.xOrgKey)),
            http.post("/v1/test/baits", bearer(f.xOrgKey), "{\"label\": \"org-write\"}"));

    for (HttpResponse<String> response : responses) {
      assertThat(response.statusCode()).isEqualTo(422);
      JsonNode error = json(response).get("error");
      assertThat(error.get("code").asString()).isEqualTo("validation_failed");
      assertThat(error.get("fields")).hasSize(1);
      assertThat(error.get("fields").get(0).get("field").asString()).isEqualTo("account_id");
      assertThat(error.get("fields").get(0).get("reason").asString()).isEqualTo("required");
      assertThat(bodyWithoutRequestId(response)).isEqualTo(bodyWithoutRequestId(responses.get(0)));
    }
    assertThat(ApiTestController.BODY_CALLS.get()).isEqualTo(before);
    assertThat(recording().statements()).noneMatch(sql -> sql.contains("tenant_bait"));
    assertThat(db.baitLabels(f.x1)).doesNotContain("org-write");
  }

  @Test
  void accountIdInAHeaderTheBodyOrThePathDoesNotChooseTheTarget() {
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("Authorization", bearer(f.xOrgKey));
    headers.put("Content-Type", "application/json");
    headers.put("X-Account-Id", f.x1.toString());
    headers.put("Account-Id", f.x1.toString());
    String body = "{\"label\": \"from-body\", \"account_id\": \"" + f.x1 + "\"}";

    HttpResponse<String> header = http.send("GET", "/v1/test/baits", headers, null);
    HttpResponse<String> inBody = http.send("POST", "/v1/test/baits", headers, body);
    HttpResponse<String> inPath = http.send("GET", "/v1/test/baits/" + f.x1, headers, null);
    HttpResponse<String> organization = http.send("GET", ORGANIZATION_BAITS, headers, null);

    for (HttpResponse<String> response : List.of(header, inBody, inPath)) {
      assertThat(response.statusCode()).isEqualTo(422);
      assertThat(json(response).get("error").get("fields").get(0).get("field").asString())
          .isEqualTo("account_id");
    }
    assertThat(json(organization).get("level").asString()).isEqualTo("ORG");
    assertThat(json(organization).get("on_behalf_of").asString()).isEmpty();
  }

  @Test
  void emptyOrMalformedAccountIdIsAValidationFailureAfterAuthentication() {
    Map<String, String> reasons = new LinkedHashMap<>();
    reasons.put("?account_id=", "invalid_format");
    reasons.put("?account_id", "invalid_format");
    reasons.put("?account_id=not-a-uuid", "invalid_format");
    reasons.put("?account_id=" + f.x1.toString().toUpperCase(), "invalid_format");
    reasons.put("?account_id=" + f.x1 + "%00", "invalid_format");

    reasons.forEach((query, reason) -> {
      for (Credential credential : List.of(f.xOrgKey, f.x1Key)) {
        HttpResponse<String> response = http.get("/v1/test/baits" + query, bearer(credential));
        assertThat(response.statusCode()).as(query).isEqualTo(422);
        JsonNode field = json(response).get("error").get("fields").get(0);
        assertThat(field.get("field").asString()).as(query).isEqualTo("account_id");
        assertThat(field.get("reason").asString()).as(query).isEqualTo(reason);
        assertThat(response.body()).as(query).doesNotContain("not-a-uuid");
      }
      assertThat(http.get("/v1/test/baits" + query, null).statusCode()).as(query).isEqualTo(401);
      assertThat(http.get("/v1/test/baits" + query, bearer(f.x1Revoked)).statusCode())
          .as(query)
          .isEqualTo(401);
      assertThat(http.get("/v1/test/baits" + query, bearer(f.xOffKey)).statusCode())
          .as(query)
          .isEqualTo(403);
    });
    // Percent-encoding inválido, que o cliente HTTP comum não manda.
    String raw =
        http.raw("GET", "/v1/test/baits?account_id=%ZZ", "Authorization: " + bearer(f.xOrgKey));
    assertThat(raw).startsWith("HTTP/1.1 422 ").contains("\"field\":\"account_id\"");
    assertThat(http.raw("GET", "/v1/test/baits?account_id=%ZZ")).startsWith("HTTP/1.1 401 ");
  }

  /** Repetido, o parâmetro não diz qual conta vale: 400, e nem a primeira nem a última é usada. */
  @Test
  void repeatedAccountIdIsABadRequestAfterAuthentication() {
    for (String query :
        List.of(
            "?account_id=" + f.x1 + "&account_id=" + f.x1,
            "?account_id=" + f.x1 + "&account_id=" + f.x2,
            "?account_id=" + f.x1 + "&account%5Fid=" + f.x2,
            "?account_id=&account_id=" + f.x1)) {
      for (Credential credential : List.of(f.xOrgKey, f.x1Key)) {
        HttpResponse<String> response = http.get("/v1/test/baits" + query, bearer(credential));

        assertThat(response.statusCode()).as(query).isEqualTo(400);
        JsonNode error = json(response).get("error");
        assertThat(error.get("code").asString()).as(query).isEqualTo("bad_request");
        assertThat(error.get("fields").size()).as(query).isEqualTo(1);
        JsonNode field = error.get("fields").get(0);
        assertThat(field.get("field").asString()).as(query).isEqualTo("account_id");
        assertThat(field.get("reason").asString()).as(query).isEqualTo("duplicate_parameter");
        assertThat(response.body()).as(query).doesNotContain(f.x1.toString(), f.x2.toString());
      }
      assertThat(http.get("/v1/test/baits" + query, null).statusCode()).as(query).isEqualTo(401);
      assertThat(http.get("/v1/test/baits" + query, bearer(f.x1Revoked)).statusCode())
          .as(query)
          .isEqualTo(401);
      assertThat(http.get("/v1/test/baits" + query, bearer(f.xOffKey)).statusCode())
          .as(query)
          .isEqualTo(403);
    }
  }

  // Teto de corpo antes da autenticação

  @Test
  void bodyAboveTheLimitIsRefusedBeforeAuthenticationWithTheSameResponse() {
    GeneratedApiKey lookalike = KEYS.generate("production");
    String canary = "canario-" + UUID.randomUUID();
    String body = "{\"label\": \"" + canary + "x".repeat(262_144) + "\"}";
    Map<String, String> authorizations = new LinkedHashMap<>();
    authorizations.put("no credential", null);
    authorizations.put("malformed", "Bearer " + lookalike.key().reveal().replace(".", ""));
    authorizations.put("valid", bearer(f.x1Key));
    authorizations.put("revoked", bearer(f.x1Revoked));
    authorizations.put("other environment", bearer(f.x3SandboxKey).replace("ak_test_", "ak_live_"));
    authorizations.put("lookalike", "Bearer " + lookalike.key().reveal());
    int callsBefore = counting().calls();
    recording().clear();

    Map<String, HttpResponse<String>> responses = new LinkedHashMap<>();
    authorizations.forEach((name, authorization) ->
        responses.put(name, http.post("/v1/test/baits", authorization, body)));

    HttpResponse<String> reference = responses.get("no credential");
    assertThat(reference.statusCode()).isEqualTo(413);
    assertThat(json(reference).get("error").get("code").asString()).isEqualTo("payload_too_large");
    responses.forEach((name, response) -> {
      assertThat(response.statusCode()).as(name).isEqualTo(413);
      assertThat(bodyWithoutRequestId(response))
          .as(name)
          .isEqualTo(bodyWithoutRequestId(reference));
      assertThat(headersWithoutRequestId(response))
          .as(name)
          .isEqualTo(headersWithoutRequestId(reference));
      assertThat(response.headers().firstValue("WWW-Authenticate")).as(name).isEmpty();
      assertThat(response.body()).as(name).doesNotContain(canary, lookalike.keyId());
    });
    assertThat(counting().calls()).isEqualTo(callsBefore);
    assertThat(recording().statements())
        .noneMatch(sql -> sql.contains("resolve_credential") || sql.contains("tenant_bait"));
  }

  // Contexto da requisição

  @Test
  void requestContextIsClearedAfterEveryRequestEvenAfterAnException() {
    probe.clear();

    JsonNode inside = json(http.get("/v1/test/context", bearer(f.x1Key)));
    HttpResponse<String> failure = http.get("/v1/test/context-failure", bearer(f.x1Key));
    HttpResponse<String> anonymous = http.get("/v1/test/context", null);
    HttpResponse<String> health = http.get("/actuator/health", null);
    JsonNode again = json(http.get("/v1/test/context", bearer(f.x2Key)));

    assertThat(inside.get("authenticated").asBoolean()).isTrue();
    assertThat(inside.get("declared_outside").asBoolean()).isFalse();
    assertThat(inside.get("declared_inside").asBoolean()).isTrue();
    assertThat(failure.statusCode()).isEqualTo(500);
    assertThat(anonymous.statusCode()).isEqualTo(401);
    assertThat(health.statusCode()).isEqualTo(200);
    assertThat(again.get("thread").asString()).isEqualTo(inside.get("thread").asString());
    List<String> records = probe.records();
    assertThat(records).isNotEmpty();
    String thread = inside.get("thread").asString();
    assertThat(records)
        .allSatisfy(record ->
            assertThat(record)
                .contains(" " + thread + " ")
                .endsWith("authenticated=false declared=false"));
  }

  // Apoio

  /** As linhas de X1, inclusive as gravadas por outros testes da classe, e nenhuma outra. */
  private static void assertOnlyX1(List<String> labels) {
    assertThat(labels).contains("x1-a", "x1-b").allMatch(label -> label.startsWith("x1-"));
  }

  /** Caminho de teste com a conta-alvo no parâmetro {@code account_id}. */
  private static String onBehalf(UUID account, String rest) {
    return "/v1/test" + rest + (rest.contains("?") ? "&" : "?") + "account_id=" + account;
  }

  private static List<String> labels(JsonNode body) {
    List<String> labels = new ArrayList<>();
    body.get("labels").forEach(node -> labels.add(node.asString()));
    return labels;
  }

  private static String enc(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  /** Resposta crua sem as linhas que mudam a cada requisição. */
  private static String withoutVaryingLines(String response) {
    StringBuilder kept = new StringBuilder();
    for (String line : response.split("\r\n")) {
      if (line.startsWith("Date:") || line.startsWith("X-Request-Id:")) {
        continue;
      }
      kept.append(line.replaceAll("\"request_id\":\"[^\"]*\"", "")).append('\n');
    }
    return kept.toString();
  }
}
