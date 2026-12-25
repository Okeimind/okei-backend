package io.github.okeimind.ops.internal.guard;

import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.ops.internal.guard.MainTriggers.Trigger;
import io.github.okeimind.ops.internal.guard.SimulatedCatalog.FunctionRow;
import io.github.okeimind.ops.internal.guard.SimulatedCatalog.RoleRow;
import io.github.okeimind.ops.internal.guard.SimulatedCatalog.RuleRow;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Os caminhos de desvio e de falha da conferência dos gatilhos para a varredura de log, sem Docker:
 * gatilho a mais, trocado e desligado, função com outro corpo, ajuste e dono, regra numa tabela
 * fora da lista, papel que pode pôr a sessão em réplica, e a leitura do catálogo que falha com o
 * texto do banco. Cada nome e cada texto que quem ataca escolhe leva um canário gerado por código.
 */
public final class MainTriggerGuardLogScan {

  private static final SecureRandom RANDOM = new SecureRandom();

  public final Map<String, String> canaries = new LinkedHashMap<>();
  public final List<String> lines = new ArrayList<>();
  public final List<String> metrics = new ArrayList<>();
  public final List<String> results = new ArrayList<>();

  /** O que a conferência leu, para o controle de que os canários chegaram a ela. */
  public final List<String> read = new ArrayList<>();

  private MainTriggerGuardLogScan() {}

  public static MainTriggerGuardLogScan run() {
    MainTriggerGuardLogScan scan = new MainTriggerGuardLogScan();
    try (CapturedLogs logs = CapturedLogs.start()) {
      scan.exercise();
      scan.lines.addAll(logs.lines());
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
    return scan;
  }

  private String canary(String name) {
    byte[] bytes = new byte[8];
    RANDOM.nextBytes(bytes);
    String value = "canary_" + HexFormat.of().formatHex(bytes);
    canaries.put(name, value);
    return value;
  }

  private void exercise() throws SQLException {
    SimulatedCatalog catalog = SimulatedCatalog.migrated();
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    MainTriggerGuard guard = new MainTriggerGuard(catalog.dataSource(), registry);
    MainTriggerGuardJob job =
        new MainTriggerGuardJob(
            guard,
            Clock.fixed(Instant.parse("2026-12-24T10:00:00.123456Z"), ZoneOffset.UTC),
            registry);
    String function = "public." + canary("function name") + "()";
    catalog.put(
        new Trigger("audit_event", canary("trigger name"), "BEFORE ROW INSERT", function, "O"));
    catalog.put(
        new Trigger("outbox_event", "outbox_event_has_trail", "AFTER ROW INSERT", function, "D"));
    catalog.functions.put(
        "control_run_database_time",
        new FunctionRow(
            "control_run_database_time()",
            "BEGIN RETURN NEW; END -- " + canary("function body"),
            true,
            List.of("search_path=" + canary("function setting")),
            canary("function owner")));
    catalog.rules.add(new RuleRow(canary("table with a rule"), "r", canary("rule name")));
    catalog.roles.add(new RoleRow(canary("role name"), true, true));
    catalog.rules.forEach(row -> read.add(row.toString()));
    catalog.roles.forEach(row -> read.add(row.toString()));
    catalog.triggers.values().forEach(row -> read.add(row.toString()));
    catalog.functions.values().forEach(row -> read.add(row.toString()));

    guard.verify().forEach(finding -> results.add(finding.toString()));
    job.verify();
    catalog.failure =
        new SQLException("relation \"" + canary("database message") + "\" is locked", "55P03");
    read.add(String.valueOf(catalog.failure.getMessage()));
    job.verify();

    results.add(guard.toString());
    registry.getMeters().forEach(meter -> metrics.add(meter.getId().toString()));
  }
}
