package io.github.okeimind.ops.cli;

import io.github.okeimind.iam.operator.OperatorRegistryException;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.ops.cli.OpsToolFakes.Output;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Caminhos de falha da ferramenta de operação, com canário em cada valor que poderia vazar: o nome
 * do operador e da organização, o argumento {@code --operator}, a mensagem do driver com a linha
 * recusada e a mensagem de uma falha inesperada. Guarda as linhas de log, as saídas padrão e de
 * erro e os canários, para o {@code LogPiiScanTest} conferir.
 */
public final class OpsFailureLogScan {

  public final List<String> lines;
  public final List<String> outputs = new ArrayList<>();
  public final Map<String, String> canaries = new LinkedHashMap<>();

  private OpsFailureLogScan(List<String> lines) {
    this.lines = lines;
  }

  public static OpsFailureLogScan run() {
    String name = "Canario nome " + UUID.randomUUID();
    String argument = "canario-operador-" + UUID.randomUUID();
    String driver = "Canario linha " + UUID.randomUUID();
    String unexpected = "canario-falha-" + UUID.randomUUID();
    List<Output> outputs = new ArrayList<>();
    List<String> lines;
    try (CapturedLogs captured = CapturedLogs.start()) {
      // Cadastro: --bootstrap com operador existente, último operador ativo e trava ocupada.
      OpsToolFakes registry = new OpsToolFakes();
      UUID only = registry.activeOperator();
      outputs.add(registry.run("register-operator", "--bootstrap", "--name", name));
      outputs.add(
          registry.run(
              "deactivate-operator", "--target", only.toString(), "--operator", only.toString()));
      registry.registryFailure =
          new OperatorRegistryException(OperatorRegistryException.Reason.REGISTRY_BUSY);
      outputs.add(registry.run("register-operator", "--name", name, "--operator", only.toString()));

      // Identidade recusada com o argumento-canário.
      OpsToolFakes identity = new OpsToolFakes();
      outputs.add(
          identity.run(
              "create-organization",
              "--environment",
              "production",
              "--name",
              name,
              "--operator",
              argument));

      // Provisionamento: falha de INSERT com a linha recusada, falha no COMMIT e falha inesperada.
      OpsToolFakes provisioning = new OpsToolFakes();
      UUID operator = provisioning.activeOperator();
      String[] create = {
        "create-organization",
        "--environment",
        "production",
        "--name",
        name,
        "--operator",
        operator.toString()
      };
      provisioning.organizationFailure = OpsToolFakes.driverFailure(driver, "23514");
      outputs.add(provisioning.run(create));
      provisioning.organizationFailure = null;
      provisioning.commitFailure = OpsToolFakes.commitFailure("40001");
      outputs.add(provisioning.run(create));
      provisioning.commitFailure = null;
      provisioning.organizationFailure = new IllegalStateException(unexpected);
      outputs.add(provisioning.run(create));

      // Estado da organização: queda entre os dois eventos.
      OpsToolFakes status = new OpsToolFakes();
      UUID statusOperator = status.activeOperator();
      status.appendFailure = OpsToolFakes.auditFailure("P0001");
      status.failingEventType = "organization.deactivated";
      outputs.add(
          status.run(
              "deactivate-organization",
              "--organization",
              UUID.randomUUID().toString(),
              "--operator",
              statusOperator.toString()));
      lines = captured.lines();
    }
    OpsFailureLogScan scan = new OpsFailureLogScan(lines);
    outputs.forEach(output -> scan.outputs.add(output.out() + output.err()));
    scan.canaries.put("operator or organization name", name);
    scan.canaries.put("operator argument", argument);
    scan.canaries.put("refused row in the driver message", driver);
    scan.canaries.put("unexpected failure message", unexpected);
    return scan;
  }
}
