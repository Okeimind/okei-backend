package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.OkeiApplication;
import io.github.okeimind.api.HmacKeys;
import io.github.okeimind.db.CredentialFixtures.Credential;
import io.github.okeimind.ops.cli.OpsToolHarness;
import io.github.okeimind.ops.cli.OpsToolHarness.Run;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.TestEnvironments;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Desativação e reativação da organização pela ferramenta: {@code UPDATE (status)} pelo {@code
 * app_ops} no escopo {@code org} da organização e um evento na cadeia da organização de cada
 * ambiente, na mesma transação. Na API, com o relógio simulado e o cache de 15 segundos, a
 * credencial da organização e as das contas dela recebem 403 em até 16 segundos nas duas
 * instâncias, e voltam a 200 depois da reativação; a organização irmã não muda.
 */
class OrganizationStatusIT extends ApiTestBase {

  private static ConfigurableApplicationContext second;

  private OpsToolHarness tool;
  private UUID operator;

  /** Segunda instância da API no mesmo banco, com o próprio relógio simulado e o próprio cache. */
  private ConfigurableApplicationContext secondInstance() {
    if (second == null) {
      second =
          new SpringApplicationBuilder(OkeiApplication.class, ApiTestConfiguration.class)
              .profiles("api")
              .initializers(new io.github.okeimind.api.ApiRole.Initializer())
              .properties(TestEnvironments.OUTSIDE_LOCAL_MODE)
              .run(
                  "--server.port=0",
                  "--server.address=127.0.0.1",
                  "--spring.autoconfigure.exclude=",
                  "--spring.flyway.enabled=false",
                  "--spring.datasource.url=" + db.jdbcUrl(),
                  "--spring.datasource.username=app_api",
                  "--okei.database.migration-role=" + db.migrationRole(),
                  "--spring.datasource.password=" + db.passwordOf("app_api"),
                  "--spring.datasource.hikari.maximum-pool-size=2",
                  "--" + HmacKeys.CURSOR_KEY + "=" + ApiTestDatabase.CURSOR_KEY);
    }
    return second;
  }

  @AfterAll
  static void stopSecondInstance() {
    if (second != null) {
      second.close();
      second = null;
    }
  }

  @BeforeEach
  void operator() throws SQLException {
    tool = new OpsToolHarness(db.database());
    operator = tool.insertOperator("Operadora do estado", "active");
  }

  /** Organização da ferramenta com credenciais de organização e de conta nos dois ambientes. */
  private record Tenant(UUID organization, List<String> keys) {}

  private Tenant newTenant() throws SQLException {
    Run created =
        tool.run(
            "create-organization",
            "--environment",
            "production",
            "--name",
            "Organização do estado " + UUID.randomUUID(),
            "--operator",
            operator.toString());
    UUID organization = created.id("Organização");
    List<String> keys = new ArrayList<>();
    keys.add("Bearer " + created.value("Chave"));
    keys.add(
        "Bearer "
            + tool.run(
                    "issue-organization-credential",
                    "--organization",
                    organization.toString(),
                    "--environment",
                    "sandbox",
                    "--operator",
                    operator.toString())
                .value("Chave"));
    for (String environment : List.of("production", "sandbox")) {
      UUID account = UUID.randomUUID();
      db.createAccount(account, organization, environment, ApiFixtures.START);
      Credential credential =
          db.createCredential(ApiFixtures.account(organization, account, environment));
      keys.add(bearer(credential));
    }
    return new Tenant(organization, keys);
  }

  private Run status(String command, UUID organization) {
    return tool.run(
        command, "--organization", organization.toString(), "--operator", operator.toString());
  }

  /** Status HTTP de cada chave na rota de teste, nas duas instâncias. */
  private List<Integer> statuses(List<String> keys) {
    ApiHttp other =
        new ApiHttp(
            Integer.parseInt(secondInstance().getEnvironment().getProperty("local.server.port")));
    List<Integer> statuses = new ArrayList<>();
    for (ApiHttp instance : List.of(http, other)) {
      for (String key : keys) {
        statuses.add(instance.get("/v1/test/context", key).statusCode());
      }
    }
    return statuses;
  }

  private void setClocks(Instant instant) {
    clock.set(instant);
    secondInstance().getBean(MutableClock.class).set(instant);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"2026-03-02T12:00:00Z", "2026-03-02T12:00:00.500Z", "2026-03-02T12:00:00.123456Z"})
  void deactivationForbidsEveryCredentialOfTheOrganizationWithinSixteenSecondsOnBothInstances(
      String startText) throws Exception {
    Instant start = Instant.parse(startText);
    setClocks(start);
    Tenant tenant = newTenant();
    Tenant sister = newTenant();
    List<Integer> allOk = List.of(200, 200, 200, 200, 200, 200, 200, 200);
    assertThat(statuses(tenant.keys())).isEqualTo(allOk);
    assertThat(statuses(sister.keys())).isEqualTo(allOk);

    setClocks(start.plusSeconds(1));
    Run deactivated = status("deactivate-organization", tenant.organization());
    assertThat(deactivated.exit()).isZero();
    assertThat(deactivated.outLines())
        .containsExactly("Organização desativada: " + tenant.organization());

    setClocks(start.plusSeconds(16));
    assertThat(statuses(tenant.keys())).containsOnly(403).hasSize(8);
    assertThat(statuses(sister.keys())).isEqualTo(allOk);

    setClocks(start.plusSeconds(17));
    assertThat(status("reactivate-organization", tenant.organization()).exit()).isZero();
    setClocks(start.plusSeconds(32));
    assertThat(statuses(tenant.keys())).isEqualTo(allOk);
    assertThat(statuses(sister.keys())).isEqualTo(allOk);
  }

  @Test
  void eachChangeRecordsOneEventInTheOrganizationChainOfEachEnvironment() throws Exception {
    Tenant tenant = newTenant();

    Run probe = status("deactivate-organization", tenant.organization());
    assertThat(probe.exit()).as(probe.err()).isZero();
    assertThat(
            tool.rows("SELECT status FROM public.organization WHERE id = ?", tenant.organization()))
        .containsExactly("deactivated");
    assertThat(status("reactivate-organization", tenant.organization()).exit()).isZero();

    assertThat(
            tool.rows(
                "SELECT environment, seq, event_type, actor_type, actor_id, account_id"
                    + " FROM public.audit_event WHERE scope_type = 'organization'"
                    + " AND scope_id = ? AND event_type LIKE 'organization.%activated'"
                    + " ORDER BY environment, seq",
                tenant.organization()))
        .containsExactly(
            "production|3|organization.deactivated|operator|" + operator + "|null",
            "production|4|organization.reactivated|operator|" + operator + "|null",
            "sandbox|2|organization.deactivated|operator|" + operator + "|null",
            "sandbox|3|organization.reactivated|operator|" + operator + "|null");
    assertThat(
            tool.rows("SELECT status FROM public.organization WHERE id = ?", tenant.organization()))
        .containsExactly("active");
  }

  @Test
  void changeThatIsAlreadyInPlaceOrOfAMissingOrganizationIsRefused() throws Exception {
    Tenant tenant = newTenant();

    assertThat(status("reactivate-organization", tenant.organization()).err())
        .isEqualTo("erro: organization_not_deactivated\n");
    assertThat(status("deactivate-organization", UUID.randomUUID()).err())
        .isEqualTo("erro: organization_not_found\n");
    assertThat(status("deactivate-organization", tenant.organization()).exit()).isZero();
    assertThat(status("deactivate-organization", tenant.organization()).err())
        .isEqualTo("erro: organization_not_active\n");
  }

  /** A queda entre os dois eventos (o do sandbox falha) desfaz o UPDATE e o primeiro evento. */
  @Test
  void failureInTheSecondEventUndoesTheUpdateAndTheFirstEvent() throws Exception {
    Tenant tenant = newTenant();
    long events =
        tool.count(
            "SELECT count(*) FROM public.audit_event WHERE scope_id = ?", tenant.organization());
    Run run;
    try (Connection admin = db.admin();
        Statement statement = admin.createStatement()) {
      statement.execute(
          "CREATE FUNCTION public.test_refuse_sandbox_status() RETURNS trigger LANGUAGE plpgsql"
              + " AS $$ BEGIN IF NEW.environment = 'sandbox'"
              + " AND NEW.event_type = 'organization.deactivated' THEN"
              + " RAISE EXCEPTION 'injected failure' USING ERRCODE = 'P0001'; END IF;"
              + " RETURN NEW; END $$");
      statement.execute(
          "CREATE TRIGGER test_refuse_sandbox_status BEFORE INSERT ON public.audit_event"
              + " FOR EACH ROW EXECUTE FUNCTION public.test_refuse_sandbox_status()");
      try {
        run = status("deactivate-organization", tenant.organization());
      } finally {
        statement.execute("DROP TRIGGER test_refuse_sandbox_status ON public.audit_event");
        statement.execute("DROP FUNCTION public.test_refuse_sandbox_status()");
      }
    }

    assertThat(run.exit()).isEqualTo(5);
    assertThat(run.out()).isEmpty();
    assertThat(
            tool.rows("SELECT status FROM public.organization WHERE id = ?", tenant.organization()))
        .containsExactly("active");
    assertThat(
            tool.count(
                "SELECT count(*) FROM public.audit_event WHERE scope_id = ?",
                tenant.organization()))
        .isEqualTo(events);
  }

  // Ataques por SQL direto

  @Test
  void opsRoleInTheContextOfAnotherOrganizationChangesNothingAndApiRoleIsDenied() throws Exception {
    Tenant target = newTenant();
    Tenant other = newTenant();
    try (Connection ops = db.database().connectAs("app_ops")) {
      ops.setAutoCommit(false);
      openOrgContext(ops, other.organization());
      try (PreparedStatement update =
          ops.prepareStatement(
              "UPDATE public.organization SET status = 'deactivated' WHERE id = ?")) {
        update.setObject(1, target.organization());
        assertThat(update.executeUpdate()).isZero();
      }
      ops.commit();
    }
    try (Connection api = db.database().connectAs("app_api");
        Statement statement = api.createStatement()) {
      assertThatThrownBy(() ->
              statement.executeUpdate(
                  "UPDATE public.organization SET status = 'deactivated' WHERE id = '"
                      + target.organization()
                      + "'"))
          .isInstanceOfSatisfying(
              SQLException.class, error -> assertThat(error.getSQLState()).isEqualTo("42501"));
    }
    assertThat(
            tool.rows("SELECT status FROM public.organization WHERE id = ?", target.organization()))
        .containsExactly("active");
    // Controle: a desativação pela ferramenta passa.
    assertThat(status("deactivate-organization", target.organization()).exit()).isZero();
  }

  private static void openOrgContext(Connection connection, UUID organization) throws SQLException {
    try (PreparedStatement open =
        connection.prepareStatement(
            "SELECT public.open_tenant_context('org', 'production', ?, NULL)")) {
      open.setObject(1, organization);
      open.execute();
    }
  }
}
