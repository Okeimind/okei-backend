package io.github.okeimind.ops.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.iam.operator.OperatorRegistryException;
import io.github.okeimind.ops.cli.OpsToolFakes.Output;
import io.github.okeimind.tenancy.TenantContextException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Saída da ferramenta, sem banco: a mensagem de sucesso com a organização, a credencial e a chave,
 * nessa ordem, mais o aviso; a chave só depois do {@code COMMIT}; e, na falha, só o motivo
 * categorizado e o SQLSTATE, nunca a mensagem do driver.
 */
class ProvisioningToolOutputTest {

  private final OpsToolFakes tool = new OpsToolFakes();
  private final UUID operator = tool.activeOperator();

  private Output create(String name) {
    return tool.run(
        "create-organization",
        "--environment",
        "production",
        "--name",
        name,
        "--operator",
        operator.toString());
  }

  @Test
  void successPrintsTheOrganizationTheCredentialAndTheKeyInOrderPlusTheNotice() {
    Output run = create("Organização");

    assertThat(run.exit()).isZero();
    assertThat(run.err()).isEmpty();
    List<String> lines = List.of(run.out().split("\n"));
    assertThat(lines).hasSize(4);
    assertThat(lines.get(0)).matches("Organização: [0-9a-f-]{36}");
    assertThat(lines.get(1)).matches("Credencial: [0-9a-f-]{36}");
    assertThat(lines.get(2)).isEqualTo("Chave: " + tool.lastKey);
    assertThat(lines.get(3)).isEqualTo(OpsCommands.KEY_NOTICE);
    assertThat(run.out().indexOf(tool.lastKey)).isEqualTo(run.out().lastIndexOf(tool.lastKey));
    assertThat(tool.appended).containsExactly("organization.created", "credential.created");
  }

  /**
   * Saída padrão que falha depois do {@code COMMIT} (fechada, cano quebrado, disco cheio): a
   * ferramenta não sai com 0 e diz na saída de erro o que foi gravado, com o {@code key_id} e a
   * instrução de reemitir, sem a chave.
   */
  @Test
  void brokenStandardOutputDoesNotExitWithZeroAndTellsWhatWasRecorded() {
    PrintStream broken =
        new PrintStream(
            new OutputStream() {
              @Override
              public void write(int b) throws IOException {
                throw new IOException("Broken pipe");
              }
            },
            true,
            StandardCharsets.UTF_8);
    ByteArrayOutputStream err = new ByteArrayOutputStream();

    int exit =
        tool.execute(
            broken,
            new PrintStream(err, true, StandardCharsets.UTF_8),
            "create-organization",
            "--environment",
            "production",
            "--name",
            "Organização",
            "--operator",
            operator.toString());

    String key = String.valueOf(tool.lastKey);
    List<String> lines = List.of(err.toString(StandardCharsets.UTF_8).split("\n"));
    assertThat(exit).isEqualTo(ExitCode.OUTPUT_FAILED);
    assertThat(lines.get(0)).isEqualTo("erro: output_failed");
    assertThat(lines.get(1)).matches("Organização: [0-9a-f-]{36}");
    assertThat(lines.get(2)).matches("Credencial: [0-9a-f-]{36}");
    assertThat(lines.get(3)).isEqualTo("key_id: " + key.substring(8, 40));
    assertThat(lines.get(4)).isEqualTo(OpsCommands.LOST_KEY_NOTICE);
    assertThat(err.toString(StandardCharsets.UTF_8)).doesNotContain(key.substring(41));
  }

  /**
   * Na reemissão com a saída padrão quebrada, a saída de erro traz a credencial, o {@code key_id} e
   * o aviso, e nunca a chave nem o segredo.
   */
  @Test
  void brokenStandardOutputOnTheReissueNeverPutsTheKeyOnTheErrorOutput() {
    ByteArrayOutputStream err = new ByteArrayOutputStream();

    int exit =
        tool.execute(
            broken(),
            new PrintStream(err, true, StandardCharsets.UTF_8),
            "issue-organization-credential",
            "--organization",
            UUID.randomUUID().toString(),
            "--environment",
            "sandbox",
            "--operator",
            operator.toString());

    String key = String.valueOf(tool.lastKey);
    String text = err.toString(StandardCharsets.UTF_8);
    assertThat(exit).isEqualTo(ExitCode.OUTPUT_FAILED);
    assertThat(List.of(text.split("\n")))
        .containsExactly(
            "erro: output_failed",
            text.split("\n")[1],
            "key_id: " + key.substring(8, 40),
            OpsCommands.LOST_KEY_NOTICE);
    assertThat(text.split("\n")[1]).matches("Credencial: [0-9a-f-]{36}");
    assertThat(text).doesNotContain("ak_test_").doesNotContain(key.substring(41));
  }

  /** Nos comandos sem credencial, a saída de erro traz o que foi gravado, com os ids. */
  @Test
  void brokenStandardOutputOnTheOtherCommandsTellsTheRecordedIds() {
    UUID second = tool.activeOperator();
    UUID organization = UUID.randomUUID();
    Object[][] cases = {
      {
        new String[] {"register-operator", "--name", "Nova", "--operator", operator.toString()},
        "Operador: [0-9a-f-]{36}"
      },
      {
        new String[] {
          "deactivate-operator", "--target", second.toString(), "--operator", operator.toString()
        },
        "Operador inativado: " + second
      },
      {
        new String[] {
          "deactivate-organization",
          "--organization",
          organization.toString(),
          "--operator",
          operator.toString()
        },
        "Organização desativada: " + organization
      },
      {
        new String[] {
          "reactivate-organization",
          "--organization",
          organization.toString(),
          "--operator",
          operator.toString()
        },
        "Organização reativada: " + organization
      }
    };
    for (Object[] each : cases) {
      String[] args = (String[]) each[0];
      ByteArrayOutputStream err = new ByteArrayOutputStream();
      int exit = tool.execute(broken(), new PrintStream(err, true, StandardCharsets.UTF_8), args);
      List<String> lines = List.of(err.toString(StandardCharsets.UTF_8).split("\n"));
      assertThat(exit).as(args[0]).isEqualTo(ExitCode.OUTPUT_FAILED);
      assertThat(lines).as(args[0]).hasSize(2);
      assertThat(lines.get(0)).isEqualTo("erro: output_failed");
      assertThat(lines.get(1)).as(args[0]).matches((String) each[1]);
    }
  }

  private static PrintStream broken() {
    return new PrintStream(
        new OutputStream() {
          @Override
          public void write(int b) throws IOException {
            throw new IOException("Broken pipe");
          }
        },
        true,
        StandardCharsets.UTF_8);
  }

  @Test
  void keyIsNotPrintedWhenTheCommitFails() {
    tool.commitFailure = OpsToolFakes.commitFailure("40001");

    Output run = create("Organização");

    assertThat(run.exit()).isEqualTo(ExitCode.WRITE_FAILED);
    assertThat(run.out()).isEmpty();
    assertThat(run.err()).isEqualTo("erro: database_failure (SQLSTATE 40001)\n");
    assertThat(run.err()).doesNotContain(String.valueOf(tool.lastKey));
  }

  @Test
  void insertFailureShowsOnlyTheCategoryAndTheSqlStateWithoutTheDriverMessage() {
    String canary = "Canario " + UUID.randomUUID();
    tool.organizationFailure = OpsToolFakes.driverFailure(canary, "23514");

    Output run = create(canary);

    assertThat(run.exit()).isEqualTo(ExitCode.WRITE_FAILED);
    assertThat(run.out()).isEmpty();
    assertThat(run.err()).isEqualTo("erro: database_failure (SQLSTATE 23514)\n");
    assertThat(run.err()).doesNotContain(canary).doesNotContain("Failing row");
  }

  @Test
  void eachFailureIsOneCategorizedLineWithItsExitCode() {
    String canary = "canario-" + UUID.randomUUID();
    Object[][] cases = {
      {
        new OperatorRegistryException(OperatorRegistryException.Reason.REGISTRY_BUSY),
        4,
        "erro: registry_busy\n"
      },
      {
        new TenantContextException(TenantContextException.Reason.OPEN_FAILED),
        5,
        "erro: tenant_context open_failed\n"
      },
      {
        OpsToolFakes.auditFailure("P0001"), 5, "erro: audit_refused write_failed (SQLSTATE P0001)\n"
      },
      {new IllegalStateException(canary), 1, "erro: unexpected_failure\n"}
    };
    for (Object[] failure : cases) {
      OpsToolFakes fresh = new OpsToolFakes();
      UUID active = fresh.activeOperator();
      fresh.organizationFailure = (RuntimeException) failure[0];
      Output run =
          fresh.run(
              "create-organization",
              "--environment",
              "sandbox",
              "--name",
              "Org",
              "--operator",
              active.toString());
      assertThat(run.exit()).as(failure[2].toString()).isEqualTo(failure[1]);
      assertThat(run.err()).isEqualTo(failure[2]);
      assertThat(run.out()).isEmpty();
      assertThat(run.err()).doesNotContain(canary);
    }
  }

  @Test
  void refusedOperatorPrintsNothingButTheRefusal() {
    Output run =
        tool.run(
            "create-organization",
            "--environment",
            "production",
            "--name",
            "Org",
            "--operator",
            UUID.randomUUID().toString());

    assertThat(run.exit()).isEqualTo(ExitCode.OPERATOR_REFUSED);
    assertThat(run.out()).isEmpty();
    assertThat(run.err()).isEqualTo("erro: operator_refused\n");
    assertThat(tool.appended).isEmpty();
  }

  @Test
  void failureInTheSecondStatusEventPrintsNothing() {
    tool.appendFailure = OpsToolFakes.auditFailure("P0001");
    tool.failingEventType = "organization.deactivated";

    Output run =
        tool.run(
            "deactivate-organization",
            "--organization",
            UUID.randomUUID().toString(),
            "--operator",
            operator.toString());

    assertThat(run.exit()).isEqualTo(ExitCode.WRITE_FAILED);
    assertThat(run.out()).isEmpty();
  }
}
