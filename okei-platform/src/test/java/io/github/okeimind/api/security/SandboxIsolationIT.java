package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.PRODUCTION;
import static io.github.okeimind.api.security.ApiFixtures.SANDBOX;
import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static io.github.okeimind.api.security.ApiHttp.bodyWithoutRequestId;
import static io.github.okeimind.api.security.ApiHttp.headersWithoutRequestId;
import static io.github.okeimind.api.security.ApiHttp.json;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.db.CredentialFixtures.Credential;
import io.github.okeimind.iam.internal.SecureApiKeyGenerator;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.ops.internal.jobs.JobRunner;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantContext;
import io.github.okeimind.tenancy.TenantContextException;
import io.github.okeimind.tenancy.TenantScope;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Produção e sandbox pela cadeia real da API e pela fila: o ambiente do escopo vem só da linha da
 * credencial. A credencial de um ambiente recebe 404, igual ao do recurso inexistente, para o
 * recurso do outro em leitura, escrita, listagem e remoção; a credencial de organização não alcança
 * a conta do outro ambiente da mesma organização; valores forjados de ambiente em cabeçalho,
 * consulta, corpo e {@code X-Request-Id} não mudam nada; o prefixo trocado recebe o 401 da chave
 * desconhecida; o cache guarda a linha de cada credencial com o ambiente dela; o escopo não muda de
 * ambiente no meio da transação; o job roda no ambiente da própria linha; e log e métricas dos
 * pedidos entre ambientes não trazem valor de tenant.
 *
 * <p>Cada teste grava as próprias linhas da isca, com rótulos gerados, nas contas X1 (produção) e
 * X3 (sandbox) da organização X de {@link ApiFixtures}, e as apaga no fim.
 */
class SandboxIsolationIT extends ApiTestBase {

  private static final String PROBE = "test.environment-probe";
  private static final Map<UUID, Seen> SEEN = new ConcurrentHashMap<>();

  @Autowired TenantContext tenants;
  @Autowired ApiBaitRepository baits;
  @Autowired ObjectProvider<MeterRegistry> meters;

  private String productionLabel;
  private String sandboxLabel;

  @BeforeEach
  void insertOwnBaits() throws SQLException {
    String suffix = HexFormat.of().formatHex(UUID.randomUUID().toString().getBytes(), 0, 6);
    productionLabel = "iso-p-" + suffix;
    sandboxLabel = "iso-s-" + suffix;
    db.insertBait(f.orgX, f.x1, PRODUCTION, productionLabel);
    db.insertBait(f.orgX, f.x3Sandbox, SANDBOX, sandboxLabel);
  }

  /**
   * Tira as linhas que a classe gravou: os outros testes da API, no mesmo banco, esperam só as
   * linhas de {@link ApiFixtures} nas contas X1 e X3.
   */
  @AfterEach
  void removeOwnBaits() throws SQLException {
    try (Connection admin = db.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "DELETE FROM rls_test.tenant_bait WHERE label LIKE 'iso-%' OR label LIKE"
                    + " 'forged-%'")) {
      statement.executeUpdate();
    }
  }

  // Credencial de conta: 404 para o outro ambiente em todas as operações

  @Test
  void productionKeyGetsNotFoundForSandboxResourcesInEveryOperation() throws SQLException {
    assertOtherEnvironmentIsNotFound(f.x1Key, sandboxLabel, productionLabel, "");
    assertThat(db.baitLabels(f.x3Sandbox)).contains(sandboxLabel);
  }

  @Test
  void sandboxKeyGetsNotFoundForProductionResourcesInEveryOperation() throws SQLException {
    assertOtherEnvironmentIsNotFound(f.x3SandboxKey, productionLabel, sandboxLabel, "");
    assertThat(db.baitLabels(f.x1)).contains(productionLabel);
  }

  /**
   * A credencial de organização de um ambiente, com a conta do outro ambiente da mesma organização
   * como conta-alvo, recebe o 404 da conta inexistente; com a conta do próprio ambiente, 200.
   */
  @Test
  void organizationKeyWithTheAccountOfTheOtherEnvironmentIsTheSameNotFound() throws SQLException {
    Map<String, HttpResponse<String>> responses = new LinkedHashMap<>();
    for (Credential key : List.of(f.xOrgKey, f.xOrgSandboxKey)) {
      UUID other = key == f.xOrgKey ? f.x3Sandbox : f.x1;
      String name = key == f.xOrgKey ? "production key" : "sandbox key";
      String label = key == f.xOrgKey ? sandboxLabel : productionLabel;
      responses.put(name + " list", http.get(onBehalf(other, "/baits"), bearer(key)));
      responses.put(name + " read", http.get(onBehalf(other, "/baits/" + label), bearer(key)));
      responses.put(
          name + " write",
          http.send(
              "PUT", onBehalf(other, "/baits/" + label), jsonHeaders(key), "{\"label\":\"w\"}"));
      responses.put(
          name + " create", http.post(onBehalf(other, "/baits"), bearer(key), "{\"label\":\"c\"}"));
      responses.put(
          name + " delete",
          http.send("DELETE", onBehalf(other, "/baits/" + label), auth(key), null));
    }
    HttpResponse<String> reference =
        http.get(onBehalf(UUID.randomUUID(), "/baits"), bearer(f.xOrgKey));

    assertThat(reference.statusCode()).isEqualTo(404);
    responses.forEach((name, response) -> assertSameResponse(name, response, reference));
    assertThat(db.baitLabels(f.x3Sandbox)).contains(sandboxLabel).doesNotContain("w", "c");
    assertThat(db.baitLabels(f.x1)).contains(productionLabel).doesNotContain("w", "c");

    JsonNode own = json(http.get(onBehalf(f.x3Sandbox, "/baits"), bearer(f.xOrgSandboxKey)));
    assertThat(own.get("environment").asString()).isEqualTo(SANDBOX);
    assertThat(labels(own)).contains(sandboxLabel).doesNotContain(productionLabel);
  }

  // Valores forjados

  @Test
  void forgedEnvironmentInHeaderQueryBodyAndRequestIdDoesNotChangeTheScope() throws SQLException {
    for (Credential key : List.of(f.x1Key, f.x3SandboxKey)) {
      boolean production = key == f.x1Key;
      String own = production ? PRODUCTION : SANDBOX;
      String forged = production ? SANDBOX : PRODUCTION;
      String foreignLabel = production ? sandboxLabel : productionLabel;
      UUID foreignAccount = production ? f.x3Sandbox : f.x1;
      Map<String, String> headers = new LinkedHashMap<>();
      headers.put("Authorization", bearer(key));
      headers.put("Content-Type", "application/json");
      headers.put("X-Environment", forged);
      headers.put("X-Okei-Environment", forged);
      headers.put("Okei-Environment", forged);
      headers.put("X-Account-Id", foreignAccount.toString());
      headers.put("X-Request-Id", forged + "-" + UUID.randomUUID());
      // O account_id da consulta é a conta-alvo; forjado, ele fica no cabeçalho e no corpo.
      String query = "?environment=" + forged + "&env=" + forged;
      String created = "forged-" + UUID.randomUUID().toString().substring(0, 8);
      String body =
          "{\"label\":\""
              + created
              + "\",\"environment\":\""
              + forged
              + "\",\"account_id\":\""
              + foreignAccount
              + "\"}";

      HttpResponse<String> list = http.send("GET", "/v1/test/baits" + query, headers, null);
      HttpResponse<String> read =
          http.send("GET", "/v1/test/baits/" + foreignLabel + query, headers, null);
      HttpResponse<String> write =
          http.send("PUT", "/v1/test/baits/" + foreignLabel + query, headers, body);
      HttpResponse<String> remove =
          http.send("DELETE", "/v1/test/baits/" + foreignLabel + query, headers, null);
      HttpResponse<String> create = http.send("POST", "/v1/test/baits" + query, headers, body);

      assertThat(list.statusCode()).isEqualTo(200);
      assertThat(json(list).get("environment").asString()).isEqualTo(own);
      assertThat(labels(json(list))).doesNotContain(foreignLabel);
      assertThat(read.statusCode()).isEqualTo(404);
      assertThat(write.statusCode()).isEqualTo(404);
      assertThat(remove.statusCode()).isEqualTo(404);
      assertThat(create.statusCode()).isEqualTo(201);
      assertThat(json(create).get("environment").asString()).isEqualTo(own);
      assertThat(environmentOfBait(created)).isEqualTo(own);
    }
    assertThat(db.baitLabels(f.x3Sandbox)).contains(sandboxLabel);
    assertThat(db.baitLabels(f.x1)).contains(productionLabel);
  }

  // Prefixo da chave

  @Test
  void swappedPrefixGetsTheSameUnauthorizedAsAnUnknownKey() {
    String productionAsSandbox = f.x1Key.key().replaceFirst("^ak_live_", "ak_test_");
    String sandboxAsProduction = f.x3SandboxKey.key().replaceFirst("^ak_test_", "ak_live_");
    String unknown = new SecureApiKeyGenerator().generate(SANDBOX).key().reveal();

    // As duas linhas entram no cache antes do ataque.
    assertThat(http.get("/v1/test/baits", bearer(f.x1Key)).statusCode()).isEqualTo(200);
    assertThat(http.get("/v1/test/baits", bearer(f.x3SandboxKey)).statusCode()).isEqualTo(200);

    HttpResponse<String> reference = http.get("/v1/test/baits", "Bearer " + unknown);
    assertThat(reference.statusCode()).isEqualTo(401);
    assertSameResponse(
        "production key with ak_test_",
        http.get("/v1/test/baits", "Bearer " + productionAsSandbox),
        reference);
    assertSameResponse(
        "sandbox key with ak_live_",
        http.get("/v1/test/baits", "Bearer " + sandboxAsProduction),
        reference);
  }

  // Cache de credencial

  /**
   * As duas credenciais têm o mesmo nome e estão no cache ao mesmo tempo; cada resposta traz o
   * ambiente e a conta da própria linha, em rodadas alternadas.
   */
  @Test
  void credentialCacheServesEachRowWithItsOwnEnvironment() {
    passTheCache();
    int before = counting().calls();
    for (int round = 0; round < 5; round++) {
      JsonNode production = json(http.get("/v1/test/baits", bearer(f.x1Key)));
      JsonNode sandbox = json(http.get("/v1/test/baits", bearer(f.x3SandboxKey)));

      assertThat(production.get("credential").asString()).isEqualTo(f.x1Key.id().toString());
      assertThat(production.get("environment").asString()).isEqualTo(PRODUCTION);
      assertThat(production.get("account").asString()).isEqualTo(f.x1.toString());
      assertThat(labels(production)).contains(productionLabel).doesNotContain(sandboxLabel);
      assertThat(sandbox.get("credential").asString()).isEqualTo(f.x3SandboxKey.id().toString());
      assertThat(sandbox.get("environment").asString()).isEqualTo(SANDBOX);
      assertThat(sandbox.get("account").asString()).isEqualTo(f.x3Sandbox.toString());
      assertThat(labels(sandbox)).contains(sandboxLabel).doesNotContain(productionLabel);
    }
    assertThat(counting().calls() - before).isEqualTo(10);
  }

  // Troca de ambiente na transação

  @Test
  void environmentCannotChangeInsideTheTransactionAndTheFirstOneStays() {
    TenantScope production = TenantScope.account(PRODUCTION, f.orgX, f.x1);
    TenantScope sameAccountInSandbox = TenantScope.account(SANDBOX, f.orgX, f.x1);
    TenantScope sandboxAccount = TenantScope.account(SANDBOX, f.orgX, f.x3Sandbox);

    List<String> after =
        tenants.call(
            production,
            status -> {
              for (TenantScope other : List.of(sameAccountInSandbox, sandboxAccount)) {
                assertThatThrownBy(() -> tenants.call(other, inner -> baits.labels()))
                    .isInstanceOfSatisfying(
                        TenantContextException.class,
                        e ->
                            assertThat(e.reason())
                                .isEqualTo(TenantContextException.Reason.SCOPE_CHANGED));
              }
              return baits.labels();
            });

    assertThat(after).contains(productionLabel).doesNotContain(sandboxLabel);
  }

  // Fila

  /**
   * Um job de sandbox e um de produção da mesma organização, reivindicados pela {@code claim_jobs}
   * num worker {@code app_worker}: cada tratador recebe o ambiente da linha e, no escopo aberto
   * pelo {@code JobRunner}, vê só as linhas e os jobs do próprio ambiente.
   */
  @Test
  void eachJobRunsInTheEnvironmentOfItsRow() throws Exception {
    UUID sandboxJob = insertJob(f.x3Sandbox, SANDBOX);
    UUID productionJob = insertJob(f.x1, PRODUCTION);

    try (ConfigurableApplicationContext worker = startWorker()) {
      assertThat(worker.getBean(JobRunner.class).runOnce(PROBE)).isEqualTo(2);
    }

    Seen sandbox = SEEN.get(sandboxJob);
    Seen production = SEEN.get(productionJob);
    assertThat(sandbox).as("o tratador do job de sandbox rodou").isNotNull();
    assertThat(production).as("o tratador do job de produção rodou").isNotNull();
    assertThat(sandbox.environment()).isEqualTo(SANDBOX);
    assertThat(sandbox.labels()).containsExactlyInAnyOrderElementsOf(db.baitLabels(f.x3Sandbox));
    assertThat(sandbox.labels()).contains(sandboxLabel).doesNotContain(productionLabel);
    assertThat(sandbox.jobs()).contains(sandboxJob).doesNotContain(productionJob);
    assertThat(production.environment()).isEqualTo(PRODUCTION);
    assertThat(production.labels()).containsExactlyInAnyOrderElementsOf(db.baitLabels(f.x1));
    assertThat(production.jobs()).contains(productionJob).doesNotContain(sandboxJob);
  }

  // Log e métricas

  /**
   * Os pedidos entre ambientes não deixam no log nem nos rótulos de métrica o rótulo da isca, a
   * conta, a organização nem o {@code key_id}, de nenhum dos dois ambientes.
   */
  @Test
  void logsAndMetricsOfCrossEnvironmentRequestsCarryNoTenantValue() {
    List<String> lines;
    try (CapturedLogs logs = CapturedLogs.start()) {
      http.get("/v1/test/baits/" + sandboxLabel, bearer(f.x1Key));
      http.get("/v1/test/baits/" + productionLabel, bearer(f.x3SandboxKey));
      http.send("DELETE", "/v1/test/baits/" + sandboxLabel, auth(f.x1Key), null);
      http.get(onBehalf(f.x3Sandbox, "/baits"), bearer(f.xOrgKey));
      http.get("/v1/test/baits", "Bearer " + f.x1Key.key().replaceFirst("^ak_live_", "ak_test_"));
      lines = logs.lines();
    }
    List<String> values =
        List.of(
            sandboxLabel,
            productionLabel,
            f.orgX.toString(),
            f.x1.toString(),
            f.x3Sandbox.toString(),
            f.x1Key.keyId(),
            f.x3SandboxKey.keyId(),
            f.xOrgKey.keyId());
    String log = String.join("\n", lines);
    for (String value : values) {
      assertThat(log).doesNotContain(value);
    }
    MeterRegistry registry = meters.getIfAvailable();
    if (registry != null) {
      List<String> tags = new ArrayList<>();
      for (Meter meter : registry.getMeters()) {
        for (Tag tag : meter.getId().getTags()) {
          tags.add(tag.getKey() + "=" + tag.getValue());
        }
      }
      String text = String.join("\n", tags);
      for (String value : values) {
        assertThat(text).doesNotContain(value);
      }
    }
  }

  // Apoio

  private void assertOtherEnvironmentIsNotFound(
      Credential key, String foreignLabel, String ownLabel, String prefix) {
    String base = "/v1/test" + prefix + "/baits/";
    String missing = "missing-" + UUID.randomUUID();
    String body = "{\"label\":\"renamed-" + UUID.randomUUID().toString().substring(0, 8) + "\"}";

    assertSameResponse(
        "read", http.get(base + foreignLabel, bearer(key)), http.get(base + missing, bearer(key)));
    assertSameResponse(
        "write",
        http.send("PUT", base + foreignLabel, jsonHeaders(key), body),
        http.send("PUT", base + missing, jsonHeaders(key), body));
    assertSameResponse(
        "delete",
        http.send("DELETE", base + foreignLabel, auth(key), null),
        http.send("DELETE", base + missing, auth(key), null));
    JsonNode list = json(http.get("/v1/test" + prefix + "/baits", bearer(key)));
    assertThat(labels(list)).contains(ownLabel).doesNotContain(foreignLabel);

    // Controle: o mesmo pedido no próprio ambiente responde 200.
    assertThat(http.get(base + ownLabel, bearer(key)).statusCode()).isEqualTo(200);
    String renamed = ownLabel + "-r";
    assertThat(
            http.send("PUT", base + ownLabel, jsonHeaders(key), "{\"label\":\"" + renamed + "\"}")
                .statusCode())
        .isEqualTo(200);
    assertThat(http.send("DELETE", base + renamed, auth(key), null).statusCode()).isEqualTo(200);
    assertThat(http.get(base + renamed, bearer(key)).statusCode()).isEqualTo(404);
  }

  private static void assertSameResponse(
      String name, HttpResponse<String> response, HttpResponse<String> reference) {
    assertThat(response.statusCode()).as(name).isEqualTo(reference.statusCode());
    assertThat(bodyWithoutRequestId(response)).as(name).isEqualTo(bodyWithoutRequestId(reference));
    assertThat(headersWithoutRequestId(response))
        .as(name)
        .isEqualTo(headersWithoutRequestId(reference));
  }

  private static Map<String, String> auth(Credential key) {
    return ApiHttp.auth(bearer(key));
  }

  private static Map<String, String> jsonHeaders(Credential key) {
    return Map.of("Authorization", bearer(key), "Content-Type", "application/json");
  }

  private static String onBehalf(UUID account, String rest) {
    return "/v1/test" + rest + "?account_id=" + account;
  }

  private static List<String> labels(JsonNode body) {
    List<String> labels = new ArrayList<>();
    body.get("labels").forEach(node -> labels.add(node.asString()));
    return labels;
  }

  private String environmentOfBait(String label) throws SQLException {
    try (Connection admin = db.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT string_agg(environment, ',') FROM rls_test.tenant_bait WHERE label = ?")) {
      statement.setString(1, label);
      try (var result = statement.executeQuery()) {
        result.next();
        return result.getString(1);
      }
    }
  }

  private UUID insertJob(UUID account, String environment) throws SQLException {
    UUID id = UUID.randomUUID();
    try (Connection admin = db.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "INSERT INTO public.job (id, organization_id, account_id, environment, type,"
                    + " payload, max_attempts, run_at, created_at) VALUES (?, ?, ?, ?, ?,"
                    + " '{}'::jsonb, 3, clock_timestamp() - interval '1 hour',"
                    + " clock_timestamp())")) {
      statement.setObject(1, id);
      statement.setObject(2, f.orgX);
      statement.setObject(3, account);
      statement.setString(4, environment);
      statement.setString(5, PROBE);
      statement.executeUpdate();
    }
    return id;
  }

  /** Worker como {@code app_worker} no mesmo banco, com o tratador de teste. */
  private ConfigurableApplicationContext startWorker() {
    return new SpringApplicationBuilder(WorkerApplication.class)
        .properties(TestEnvironments.OUTSIDE_LOCAL_MODE)
        .web(WebApplicationType.NONE)
        .bannerMode(Banner.Mode.OFF)
        .run(
            "--spring.autoconfigure.exclude=",
            "--spring.flyway.enabled=false",
            "--spring.datasource.url=" + db.jdbcUrl(),
            "--spring.datasource.username=app_worker",
            "--spring.datasource.password=" + db.passwordOf("app_worker"),
            "--spring.datasource.hikari.maximum-pool-size=1",
            "--okei.jobs.batch-size=10",
            "--okei.jobs.lease=PT30S");
  }

  /** O que o tratador viu num job. */
  record Seen(String environment, List<String> labels, List<UUID> jobs) {}

  // Sem @Configuration, para a varredura de componentes dos outros testes não a encontrar; o
  // SpringApplicationBuilder registra os métodos @Bean da classe de origem.

  /** Worker com o tratador que lê a isca e os jobs do tipo de teste no escopo do job. */
  @EnableAutoConfiguration
  static class WorkerApplication {

    @Bean
    Clock clock() {
      return Clock.fixed(ApiFixtures.START, ZoneOffset.UTC);
    }

    @Bean
    UuidV7Generator uuidV7Generator(Clock clock) {
      return new UuidV7Generator(clock);
    }

    @Bean
    ApiBaitRepository apiBaitRepository(DataSource dataSource) {
      return new ApiBaitRepository(dataSource);
    }

    @Bean
    JobHandler environmentProbe(ApiBaitRepository bait, JdbcTemplate jdbc) {
      return new JobHandler() {
        @Override
        public String type() {
          return PROBE;
        }

        @Override
        public void handle(Job job) {
          SEEN.put(
              job.id(),
              new Seen(
                  job.tenant().environment(),
                  new ArrayList<>(bait.labels()),
                  jdbc.queryForList(
                      "SELECT id FROM public.job WHERE type = ?", UUID.class, PROBE)));
        }
      };
    }
  }
}
