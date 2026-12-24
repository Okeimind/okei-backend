package io.github.okeimind.api.security;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.iam.OrganizationCredentials;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.ops.cli.OpsToolHarness;
import io.github.okeimind.ops.cli.OpsToolHarness.Run;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Provisionamento pela ferramenta de operação, conectada como {@code app_ops} no mesmo banco da API
 * de teste: a organização nasce ativa com a primeira credencial de organização do ambiente pedido,
 * que autentica na API pela cadeia real e abre o contexto desse ambiente; os eventos vão para a
 * cadeia da organização no ambiente pedido, com o operador como ator; tudo numa transação; a chave
 * aparece uma vez, só na saída padrão, depois do {@code COMMIT}.
 */
class OrganizationProvisioningIT extends ApiTestBase {

  private static final Pattern PRODUCTION_KEY =
      Pattern.compile("ak_live_[0-9a-f]{32}\\.[A-Za-z0-9_-]{43}");
  private static final Pattern SANDBOX_KEY =
      Pattern.compile("ak_test_[0-9a-f]{32}\\.[A-Za-z0-9_-]{43}");
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private OpsToolHarness tool;
  private UUID operator;

  @BeforeEach
  void operator() throws SQLException {
    tool = new OpsToolHarness(db.database());
    operator = tool.insertOperator("Operadora do provisionamento", "active");
  }

  private Run create(String environment, String name) {
    return tool.run(
        "create-organization",
        "--environment",
        environment,
        "--name",
        name,
        "--operator",
        operator.toString());
  }

  // Resultado

  @ParameterizedTest
  @ValueSource(strings = {"production", "sandbox"})
  void provisionedOrganizationIsActiveAndItsCredentialAuthenticatesInTheRequestedEnvironment(
      String environment) throws Exception {
    String other = environment.equals("production") ? "sandbox" : "production";
    String name = "Organização " + environment + " " + UUID.randomUUID();

    Run run = create(environment, name);

    assertThat(run.exit()).isZero();
    assertThat(run.err()).isEmpty();
    UUID organization = run.id("Organização");
    UUID credential = run.id("Credencial");
    String key = run.value("Chave");
    assertThat(organization.version()).isEqualTo(7);
    assertThat(credential.version()).isEqualTo(7);
    assertThat(key).matches(environment.equals("production") ? PRODUCTION_KEY : SANDBOX_KEY);

    assertThat(
            tool.rows(
                "SELECT name, status, created_at = ? FROM public.organization WHERE id = ?",
                Timestamp.from(OpsToolHarness.CLOCK.instant()),
                organization))
        .containsExactly(name + "|active|true");
    String keyId = key.substring(8, 40);
    String secret = key.substring(41);
    assertThat(
            tool.rows(
                "SELECT organization_id, account_id, environment, key_id, expires_at,"
                    + " array_to_string(scopes, ','), encode(secret_sha256, 'hex')"
                    + " FROM public.api_credential WHERE id = ?",
                credential))
        .containsExactly(
            organization
                + "|null|"
                + environment
                + "|"
                + keyId
                + "|null|"
                + String.join(",", OrganizationCredentials.SCOPES)
                + "|"
                + sha256(secret));

    // Trilha: dois eventos na cadeia da organização do ambiente pedido; a outra fica vazia.
    assertThat(
            tool.rows(
                "SELECT seq, event_type, actor_type, actor_id, on_behalf_of, account_id,"
                    + " payload->>'credential_id' FROM public.audit_event"
                    + " WHERE scope_type = 'organization' AND scope_id = ? AND environment = ?"
                    + " ORDER BY seq",
                organization,
                environment))
        .containsExactly(
            "1|organization.created|operator|" + operator + "|null|null|null",
            "2|credential.created|operator|" + operator + "|null|null|" + credential);
    assertThat(
            tool.count(
                "SELECT count(*) FROM public.audit_event WHERE scope_id = ? AND environment = ?",
                organization,
                other))
        .isZero();
    assertThat(
            tool.rows(
                "SELECT environment, last_seq, account_id FROM public.audit_chain"
                    + " WHERE scope_type = 'organization' AND scope_id = ? ORDER BY environment",
                organization))
        .containsExactly(
            environment.equals("production") ? "production|2|null" : "production|0|null",
            environment.equals("production") ? "sandbox|0|null" : "sandbox|2|null");

    // A âncora vê a cabeça do ambiente com eventos e ignora a vazia do outro.
    String heads = "SELECT scope_id FROM public.list_advanced_heads(?) WHERE scope_id = ?";
    try (Connection worker = db.database().connectAs("app_worker");
        java.sql.PreparedStatement statement = worker.prepareStatement(heads)) {
      for (String env : List.of(environment, other)) {
        statement.setString(1, env);
        statement.setObject(2, organization);
        try (java.sql.ResultSet result = statement.executeQuery()) {
          assertThat(result.next()).as(env).isEqualTo(env.equals(environment));
        }
      }
    }

    // A credencial autentica na API, e a rota devolve o ambiente do contexto aberto.
    HttpResponse<String> response = http.get("/v1/test/accounts", "Bearer " + key);
    assertThat(response.statusCode()).isEqualTo(200);
    JsonNode body = JSON.readTree(response.body());
    assertThat(body.get("environment").asString()).isEqualTo(environment);
    assertThat(body.get("level").asString()).isEqualTo("ORG");
    assertThat(body.get("organization").asString()).isEqualTo(organization.toString());
    assertThat(body.get("credential").asString()).isEqualTo(credential.toString());
  }

  /** Canário: a chave, o segredo, o hash e o {@code key_id} gerados nesta execução. */
  @Test
  void theKeyAppearsOnceOnlyInTheStandardOutputAndNeverInLogTrailTableOrErrorOutput()
      throws Exception {
    Run run;
    List<String> logs;
    try (CapturedLogs captured = CapturedLogs.start()) {
      run = create("production", "Organização do canário");
      logs = captured.lines();
    }
    String key = run.value("Chave");
    String keyId = key.substring(8, 40);
    String secret = key.substring(41);
    String hash = sha256(secret);

    assertThat(run.out().split(Pattern.quote(key), -1)).hasSize(2);
    assertThat(run.outLines()).filteredOn(line -> line.contains(secret)).hasSize(1);
    String trail = String.join("\n", tool.rows("SELECT e::text FROM public.audit_event e"));
    String credentials =
        String.join(
            "\n",
            tool.rows(
                "SELECT c::text || encode(c.secret_sha256, 'base64') FROM public.api_credential c"));
    for (String canary : List.of(key, secret)) {
      assertThat(String.join("\n", logs)).doesNotContain(canary);
      assertThat(trail).doesNotContain(canary);
      assertThat(credentials).doesNotContain(canary);
      assertThat(run.err()).doesNotContain(canary);
    }
    for (String canary : List.of(keyId, hash)) {
      assertThat(String.join("\n", logs)).doesNotContain(canary);
      assertThat(trail).doesNotContain(canary);
      assertThat(run.err()).doesNotContain(canary);
      assertThat(run.out().replace(key, "")).doesNotContain(canary);
    }
  }

  @Test
  void outputHasTheOrganizationTheCredentialTheKeyInThisOrderAndTheSingleDisplayNotice() {
    Run run = create("sandbox", "Organização da saída");

    assertThat(run.exit()).isZero();
    List<String> lines = run.outLines();
    assertThat(lines).hasSize(4);
    assertThat(lines.get(0)).startsWith("Organização: ");
    assertThat(lines.get(1)).startsWith("Credencial: ");
    assertThat(lines.get(2)).startsWith("Chave: ak_test_");
    assertThat(lines.get(3)).contains("aparece só agora");
    assertThat(lines.subList(0, 2)).noneMatch(line -> line.contains("ak_"));
  }

  @Test
  void withoutAValidOperatorNothingIsCreated() throws SQLException {
    List<Long> before = tool.footprint();

    Run refused =
        tool.run(
            "create-organization",
            "--environment",
            "production",
            "--name",
            "Sem operador",
            "--operator",
            UUID.randomUUID().toString());

    assertThat(refused.exit()).isNotZero();
    assertThat(refused.out()).isEmpty();
    assertThat(tool.footprint()).isEqualTo(before);
  }

  @Test
  void invalidEnvironmentOrNameIsRefusedBeforeTheDatabase() throws SQLException {
    List<Long> before = tool.footprint();
    for (String[] args :
        List.of(
            new String[] {"--environment", "staging", "--name", "Org"},
            new String[] {"--environment", "production", "--name", ""},
            new String[] {"--environment", "production", "--name", "x".repeat(201)})) {
      List<String> command = new ArrayList<>(List.of("create-organization"));
      command.addAll(List.of(args));
      command.addAll(List.of("--operator", operator.toString()));
      Run refused = tool.run(command.toArray(String[]::new));
      assertThat(refused.exit()).isEqualTo(2);
      assertThat(refused.out()).isEmpty();
    }
    assertThat(tool.footprint()).isEqualTo(before);
  }

  // Transação única e saída depois do COMMIT

  /**
   * O último passo da transação falha (o {@code credential.created}): nada fica, nem a organização,
   * nem a credencial, nem as cabeças, nem o primeiro evento, e nada é impresso.
   */
  @Test
  void failureInTheLastEventUndoesTheOrganizationTheCredentialAndTheFirstEvent() throws Exception {
    List<Long> before = tool.footprint();
    Run run;
    try (Connection admin = db.admin();
        Statement statement = admin.createStatement()) {
      statement.execute(
          "CREATE FUNCTION public.test_refuse_credential_event() RETURNS trigger LANGUAGE plpgsql"
              + " AS $$ BEGIN IF NEW.event_type = 'credential.created' THEN"
              + " RAISE EXCEPTION 'injected failure' USING ERRCODE = 'P0001'; END IF;"
              + " RETURN NEW; END $$");
      statement.execute(
          "CREATE TRIGGER test_refuse_credential_event BEFORE INSERT ON public.audit_event"
              + " FOR EACH ROW EXECUTE FUNCTION public.test_refuse_credential_event()");
      try {
        run = create("production", "Organização da falha");
      } finally {
        statement.execute("DROP TRIGGER test_refuse_credential_event ON public.audit_event");
        statement.execute("DROP FUNCTION public.test_refuse_credential_event()");
      }
    }

    assertThat(run.exit()).isEqualTo(5);
    assertThat(run.out()).isEmpty();
    assertThat(run.err()).isEqualTo("erro: audit_refused write_failed (SQLSTATE P0001)\n");
    assertThat(tool.footprint()).isEqualTo(before);
    assertThat(
            tool.count(
                "SELECT count(*) FROM public.organization WHERE name = ?", "Organização da falha"))
        .isZero();
  }

  /**
   * A falha acontece no próprio {@code COMMIT}, por um gatilho adiado: a ferramenta não imprime a
   * chave de uma credencial que não existe.
   */
  @Test
  void keyIsPrintedOnlyAfterTheCommit() throws Exception {
    List<Long> before = tool.footprint();
    Run run;
    try (Connection admin = db.admin();
        Statement statement = admin.createStatement()) {
      statement.execute(
          "CREATE FUNCTION public.test_refuse_at_commit() RETURNS trigger LANGUAGE plpgsql"
              + " AS $$ BEGIN RAISE EXCEPTION 'injected commit failure' USING ERRCODE = 'P0002';"
              + " END $$");
      statement.execute(
          "CREATE CONSTRAINT TRIGGER test_refuse_at_commit AFTER INSERT ON public.api_credential"
              + " DEFERRABLE INITIALLY DEFERRED FOR EACH ROW"
              + " EXECUTE FUNCTION public.test_refuse_at_commit()");
      try {
        run = create("production", "Organização do commit");
      } finally {
        statement.execute("DROP TRIGGER test_refuse_at_commit ON public.api_credential");
        statement.execute("DROP FUNCTION public.test_refuse_at_commit()");
      }
    }

    assertThat(run.exit()).isEqualTo(5);
    assertThat(run.out()).isEmpty();
    assertThat(run.err()).isEqualTo("erro: database_failure (SQLSTATE P0002)\n");
    assertThat(tool.footprint()).isEqualTo(before);
  }

  /**
   * Falha de {@code INSERT} com a linha recusada na mensagem do PostgreSQL ({@code Failing row
   * contains}): uma vez com canário no nome da organização, outra no hash do segredo da credencial.
   * A saída de erro e o log trazem só a categoria e o SQLSTATE.
   */
  @Test
  void driverMessageWithTheRefusedRowNeverReachesTheErrorOutputNorTheLog() throws Exception {
    String canary = "Canario " + UUID.randomUUID();
    Pattern hexHash = Pattern.compile("[0-9a-f]{64}");
    for (String constraint :
        List.of(
            "ALTER TABLE public.organization ADD CONSTRAINT test_refuse_row"
                + " CHECK (name NOT LIKE 'Canario %') NOT VALID",
            "ALTER TABLE public.api_credential ADD CONSTRAINT test_refuse_row"
                + " CHECK (false) NOT VALID")) {
      String table = constraint.contains("organization") ? "organization" : "api_credential";
      Run run;
      List<String> logs;
      try (Connection admin = db.admin();
          Statement statement = admin.createStatement()) {
        statement.execute(constraint);
        try (CapturedLogs captured = CapturedLogs.start()) {
          run = create("production", canary);
          logs = captured.lines();
        } finally {
          statement.execute("ALTER TABLE public." + table + " DROP CONSTRAINT test_refuse_row");
        }
      }
      assertThat(run.exit()).as(table).isEqualTo(5);
      assertThat(run.err()).as(table).isEqualTo("erro: database_failure (SQLSTATE 23514)\n");
      String everything = run.err() + run.out() + String.join("\n", logs);
      assertThat(everything)
          .as(table)
          .doesNotContain(canary)
          .doesNotContain("Failing row")
          .doesNotContainPattern(hexHash);
    }
  }

  // Repetição, reemissão e concorrência

  @Test
  void runningTheSameCommandTwiceCreatesTwoOrganizationsAndNeverChangesTheFirst()
      throws SQLException {
    String name = "Repetida " + UUID.randomUUID();
    UUID first = create("production", name).id("Organização");
    List<String> firstRow =
        tool.rows("SELECT name, status, created_at FROM public.organization WHERE id = ?", first);
    OpsToolHarness.CLOCK.advance(java.time.Duration.ofMillis(1500));

    UUID second = create("production", name).id("Organização");

    assertThat(second).isNotEqualTo(first);
    assertThat(
            tool.rows(
                "SELECT name, status, created_at FROM public.organization WHERE id = ?", first))
        .isEqualTo(firstRow);
    assertThat(tool.count("SELECT count(*) FROM public.organization WHERE name = ?", name))
        .isEqualTo(2);
  }

  @Test
  void anotherCredentialIsIssuedInAnyEnvironmentOfAnActiveOrganization() throws Exception {
    UUID organization = create("production", "Reemissão " + UUID.randomUUID()).id("Organização");

    for (String environment : List.of("production", "sandbox", "sandbox")) {
      Run run =
          tool.run(
              "issue-organization-credential",
              "--organization",
              organization.toString(),
              "--environment",
              environment,
              "--operator",
              operator.toString());
      assertThat(run.exit()).isZero();
      assertThat(run.outLines()).hasSize(3);
      UUID credential = run.id("Credencial");
      String key = run.value("Chave");
      assertThat(key).matches(environment.equals("production") ? PRODUCTION_KEY : SANDBOX_KEY);
      assertThat(http.get("/v1/test/accounts", "Bearer " + key).statusCode()).isEqualTo(200);
      assertThat(
              tool.rows(
                  "SELECT event_type, actor_id FROM public.audit_event WHERE scope_id = ?"
                      + " AND environment = ? AND payload->>'credential_id' = ?",
                  organization,
                  environment,
                  credential.toString()))
          .containsExactly("credential.created|" + operator);
    }
    assertThat(
            tool.rows(
                "SELECT environment, count(*) FROM public.api_credential WHERE organization_id = ?"
                    + " GROUP BY environment ORDER BY environment",
                organization))
        .containsExactly("production|2", "sandbox|2");
    assertThat(
            tool.rows(
                "SELECT environment, last_seq FROM public.audit_chain WHERE scope_id = ?"
                    + " ORDER BY environment",
                organization))
        .containsExactly("production|3", "sandbox|2");
  }

  @Test
  void credentialForAMissingOrDeactivatedOrganizationIsRefusedWithoutCreatingAnything()
      throws Exception {
    UUID organization = create("production", "Desativada " + UUID.randomUUID()).id("Organização");
    db.setOrganizationStatus(organization, "deactivated");
    List<Long> before = tool.footprint();

    Run missing =
        tool.run(
            "issue-organization-credential",
            "--organization",
            UUID.randomUUID().toString(),
            "--environment",
            "production",
            "--operator",
            operator.toString());
    Run deactivated =
        tool.run(
            "issue-organization-credential",
            "--organization",
            organization.toString(),
            "--environment",
            "sandbox",
            "--operator",
            operator.toString());

    assertThat(missing.exit()).isEqualTo(4);
    assertThat(missing.err()).isEqualTo("erro: organization_not_found\n");
    assertThat(deactivated.exit()).isEqualTo(4);
    assertThat(deactivated.err()).isEqualTo("erro: organization_not_active\n");
    assertThat(missing.out() + deactivated.out()).isEmpty();
    assertThat(tool.footprint()).isEqualTo(before);
  }

  /**
   * Oito provisionamentos liberados juntos, num processo da ferramenta com oito conexões do {@code
   * app_ops}, três rodadas. A resposta esperada vem antes da corrida: oito organizações novas, uma
   * credencial de organização de cada uma, ligada a ela, e oito cadeias com {@code seq} 1 e 2 sem
   * lacuna. No contexto de cada organização nova, o {@code app_ops} só vê a própria linha.
   */
  @RepeatedTest(3)
  void eightParallelProvisioningsKeepEveryRowAndChainInItsOrganization() throws Exception {
    int volume = 8;
    String round = UUID.randomUUID().toString();
    List<String> names = new ArrayList<>();
    for (int i = 0; i < volume; i++) {
      names.add("Paralela " + round + " " + i);
    }
    OpsToolHarness parallel =
        new OpsToolHarness(
            db.database(), Map.of("spring.datasource.hikari.maximum-pool-size", volume));
    List<Run> runs = new ArrayList<>();
    try (ConfigurableApplicationContext context = parallel.open()) {
      CountDownLatch release = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(volume);
      try {
        List<Future<Run>> futures = new ArrayList<>();
        for (String name : names) {
          futures.add(
              pool.submit(() -> {
                release.await();
                return OpsToolHarness.run(
                    context,
                    "create-organization",
                    "--environment",
                    "production",
                    "--name",
                    name,
                    "--operator",
                    operator.toString());
              }));
        }
        release.countDown();
        for (Future<Run> future : futures) {
          runs.add(future.get(60, TimeUnit.SECONDS));
        }
      } finally {
        pool.shutdownNow();
      }
    }

    assertThat(runs).allSatisfy(run -> assertThat(run.exit()).isZero());
    Set<UUID> organizations = new TreeSet<>();
    for (Run run : runs) {
      UUID organization = run.id("Organização");
      UUID credential = run.id("Credencial");
      organizations.add(organization);
      assertThat(
              tool.rows(
                  "SELECT id FROM public.api_credential WHERE organization_id = ?", organization))
          .containsExactly(credential.toString());
      assertThat(
              tool.rows(
                  "SELECT seq FROM public.audit_event WHERE scope_type = 'organization'"
                      + " AND scope_id = ? AND environment = 'production' ORDER BY seq",
                  organization))
          .containsExactly("1", "2");
      assertThat(
              tool.rowsAs(
                  "app_ops",
                  "org",
                  "production",
                  organization,
                  null,
                  "SELECT id FROM public.organization"))
          .containsExactly(organization.toString());
    }
    assertThat(organizations).hasSize(volume);
    assertThat(
            tool.count(
                "SELECT count(*) FROM public.organization WHERE name LIKE ?",
                "Paralela " + round + " %"))
        .isEqualTo(volume);
  }

  private static String sha256(String text) throws Exception {
    return HexFormat.of()
        .formatHex(
            MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.US_ASCII)));
  }
}
