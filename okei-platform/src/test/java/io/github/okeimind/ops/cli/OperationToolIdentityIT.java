package io.github.okeimind.ops.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.audit.AuditTrail;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.iam.operator.OperatorIdentity;
import io.github.okeimind.iam.operator.OperatorRefusedException;
import io.github.okeimind.ops.cli.OpsToolHarness.Run;
import io.github.okeimind.tenancy.TenantContext;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Identidade exigida por toda ferramenta interna: sem {@code --operator}, com identificador
 * malformado, inexistente ou de operador inativo, todo comando é recusado da mesma forma e nada é
 * gravado; operador inativado deixa de valer na execução seguinte; e a ação numa conta grava o
 * operador como ator e a conta em {@code on_behalf_of}, visível só para a própria conta.
 */
@Testcontainers
class OperationToolIdentityIT {

  @Container private static final PostgreSQLContainer POSTGRES = MigratedPostgres.newContainer();

  private static OpsToolHarness tool;
  private static UUID active;
  private static UUID inactive;
  private static UUID organization;

  @BeforeAll
  static void migrate() throws SQLException {
    tool = new OpsToolHarness(MigratedPostgres.migrate(POSTGRES));
    active = tool.run("register-operator", "--bootstrap", "--name", "Ativa").id("Operador");
    inactive = tool.insertOperator("Inativa", "inactive");
    organization =
        tool.run(
                "create-organization",
                "--environment",
                "production",
                "--name",
                "Organização de identidade",
                "--operator",
                active.toString())
            .id("Organização");
  }

  /** Cada comando que exige operador, com os argumentos certos e sem o {@code --operator}. */
  private static List<List<String>> commands() {
    String org = organization.toString();
    return List.of(
        List.of("register-operator", "--name", "Nova"),
        List.of("deactivate-operator", "--target", active.toString()),
        List.of("create-organization", "--environment", "sandbox", "--name", "Nova"),
        List.of(
            "issue-organization-credential", "--organization", org, "--environment", "production"),
        List.of("deactivate-organization", "--organization", org),
        List.of("reactivate-organization", "--organization", org));
  }

  /** Os valores de {@code --operator} recusados; nulo é a opção ausente. */
  private static List<@Nullable String> refusedOperators() {
    List<@Nullable String> values = new ArrayList<>();
    values.add(null);
    values.add("operadora");
    values.add("1-1-1-1-1");
    values.add(UUID.randomUUID().toString());
    values.add(inactive.toString());
    return values;
  }

  @Test
  void everyCommandRefusesEveryBadIdentityTheSameWayAndWritesNothing() throws SQLException {
    List<Long> before = tool.footprint();
    for (List<String> command : commands()) {
      for (String operator : refusedOperators()) {
        List<String> args = new ArrayList<>(command);
        if (operator != null) {
          args.add("--operator");
          args.add(operator);
        }
        Run run = tool.run(args.toArray(String[]::new));
        assertThat(run.exit()).as(args.toString()).isEqualTo(ExitCode.OPERATOR_REFUSED);
        assertThat(run.err()).as(args.toString()).isEqualTo("erro: operator_refused\n");
        assertThat(run.out()).as(args.toString()).isEmpty();
      }
    }
    assertThat(tool.footprint()).isEqualTo(before);
    assertThat(tool.rows("SELECT status FROM public.organization WHERE id = ?", organization))
        .containsExactly("active");
  }

  @Test
  void operatorDeactivatedBetweenRunsStopsCountingInTheNextRunOfTheSameProcess() {
    UUID second =
        tool.run("register-operator", "--name", "Segunda", "--operator", active.toString())
            .id("Operador");
    try (ConfigurableApplicationContext context = tool.open()) {
      assertThat(
              OpsToolHarness.run(
                      context,
                      "create-organization",
                      "--environment",
                      "sandbox",
                      "--name",
                      "Antes da inativação",
                      "--operator",
                      second.toString())
                  .exit())
          .isZero();
      assertThat(
              OpsToolHarness.run(
                      context,
                      "deactivate-operator",
                      "--target",
                      second.toString(),
                      "--operator",
                      active.toString())
                  .exit())
          .isZero();

      Run refused =
          OpsToolHarness.run(
              context,
              "create-organization",
              "--environment",
              "sandbox",
              "--name",
              "Depois da inativação",
              "--operator",
              second.toString());

      assertThat(refused.exit()).isEqualTo(ExitCode.OPERATOR_REFUSED);
      assertThat(refused.err()).isEqualTo("erro: operator_refused\n");
    }
  }

  // Ação numa conta

  @Test
  void actionOnAnAccountRecordsTheOperatorOnBehalfOfTheAccountAndOnlyThatAccountSeesIt()
      throws SQLException {
    UUID account = tool.createAccountWithChain(organization, "production");
    UUID sibling = tool.createAccountWithChain(organization, "production");
    UUID otherOrganization =
        tool.run(
                "create-organization",
                "--environment",
                "production",
                "--name",
                "Outra organização",
                "--operator",
                active.toString())
            .id("Organização");
    UUID otherAccount = tool.createAccountWithChain(otherOrganization, "production");
    try (ConfigurableApplicationContext context = tool.open()) {
      AccountActionTool action =
          new AccountActionTool(
              context.getBean(TenantContext.class),
              context.getBean(OperatorIdentity.class),
              context.getBean(AuditTrail.class));

      action.act("production", organization, account, active.toString());
      assertThatThrownBy(() -> action.act("production", organization, account, inactive.toString()))
          .isInstanceOf(OperatorRefusedException.class);
      action.act("production", otherOrganization, otherAccount, active.toString());
    }

    String events =
        "SELECT scope_type, scope_id, seq, actor_type, actor_id, on_behalf_of, event_type"
            + " FROM public.audit_event WHERE scope_type = 'account' ORDER BY scope_id, seq";
    assertThat(tool.rowsAs("app_api", "account", "production", organization, account, events))
        .containsExactly(
            "account|" + account + "|1|operator|" + active + "|" + account + "|account.updated");
    assertThat(tool.rowsAs("app_api", "account", "production", organization, sibling, events))
        .isEmpty();
    assertThat(
            tool.rowsAs(
                "app_api", "account", "production", otherOrganization, otherAccount, events))
        .hasSize(1)
        .noneMatch(row -> row.contains(account.toString()));
    assertThat(tool.rowsAs("app_api", "account", "sandbox", organization, account, events))
        .isEmpty();
  }
}
