package io.github.okeimind.ops.internal.guard;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.okeimind.ops.internal.guard.MainTriggerGuard.Item;
import io.github.okeimind.ops.internal.guard.MainTriggers.Trigger;
import io.github.okeimind.ops.internal.guard.SimulatedCatalog.RoleRow;
import io.github.okeimind.ops.internal.guard.SimulatedCatalog.RuleRow;
import io.github.okeimind.shared.MutableClock;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/**
 * O que a conferência publica: as séries de rótulos fechados, o instante da última concluída e a
 * contagem das que falharam. Os nomes e os rótulos ficam escritos aqui.
 */
class MainTriggerGuardMetricsTest {

  private static final String FINDINGS = "okei.main.trigger.guard.findings";
  private static final String FAILURES = "okei.main.trigger.guard.failures";
  private static final String LAST_SUCCESS = "okei.main.trigger.guard.last.success";

  private final SimulatedCatalog catalog = SimulatedCatalog.migrated();
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final MutableClock clock =
      new MutableClock(Instant.parse("2026-12-24T10:00:00.123456Z"), ZoneOffset.UTC);
  private final MainTriggerGuardJob job =
      new MainTriggerGuardJob(
          new MainTriggerGuard(catalog.dataSource(), registry), clock, registry);

  private double findings(String table, String item) {
    return registry.get(FINDINGS).tag("table", table).tag("item", item).gauge().value();
  }

  private void disableTheDatabaseTime() {
    catalog.put(
        new Trigger(
            "control_run",
            "control_run_database_time",
            "BEFORE ROW INSERT UPDATE",
            "public.control_run_database_time()",
            "D"));
  }

  @Test
  void theSeriesHaveOnlyTheFixedTablesAndItems() {
    List<Meter.Id> ids =
        registry.find(FINDINGS).gauges().stream().map(gauge -> gauge.getId()).toList();

    assertThat(ids).hasSize(44);
    assertThat(ids)
        .allSatisfy(id ->
            assertThat(id.getTags())
                .extracting(tag -> tag.getKey())
                .containsExactly("item", "table"));
    assertThat(ids)
        .extracting(id -> id.getTag("item"))
        .containsOnly("trigger", "trigger_function", "rule", "role");
    assertThat(ids)
        .filteredOn(id -> !Set.of("other", "none").contains(id.getTag("table")))
        .hasSize(42)
        .extracting(id -> id.getTag("table"))
        .containsOnlyElementsOf(MainTriggerExpectations.TABLES);
    assertThat(registry.get(FINDINGS).tag("table", "other").gauges())
        .extracting(gauge -> gauge.getId().getTag("item"))
        .containsExactly("rule");
    assertThat(registry.get(FINDINGS).tag("table", "none").gauges())
        .extracting(gauge -> gauge.getId().getTag("item"))
        .containsExactly("role");
    assertThat(Item.values()).hasSize(4);
  }

  @Test
  void aFindingRaisesOnlyItsSeriesAndTheNextRoundLowersIt() {
    disableTheDatabaseTime();
    job.verify();

    assertThat(findings("control_run", "trigger")).isEqualTo(1);
    assertThat(findings("control_run", "trigger_function")).isZero();
    assertThat(registry.find(FINDINGS).gauges().stream().mapToDouble(gauge -> gauge.value()).sum())
        .isEqualTo(1);
    assertThat(registry.get(FAILURES).counter().count()).isZero();

    catalog.put(
        MainTriggerExpectations.triggers().stream()
            .filter(trigger -> trigger.name().equals("control_run_database_time"))
            .findFirst()
            .orElseThrow());
    job.verify();

    assertThat(findings("control_run", "trigger")).isZero();
    assertThat(registry.find(FINDINGS).gauges()).as("nenhuma série nova").hasSize(44);
  }

  /** Conclui com ou sem achado; antes da primeira conclusão a série não existe. */
  @Test
  void theInstantOfTheLastFinishedCheckIsPublished() {
    assertThat(registry.find(LAST_SUCCESS).gauge()).isNull();

    job.verify();
    assertThat(registry.get(LAST_SUCCESS).gauge().value())
        .isEqualTo(Instant.parse("2026-12-24T10:00:00Z").getEpochSecond());

    clock.advance(Duration.ofHours(24));
    disableTheDatabaseTime();
    job.verify();
    assertThat(registry.get(LAST_SUCCESS).gauge().value())
        .isEqualTo(Instant.parse("2026-12-25T10:00:00Z").getEpochSecond());
  }

  /**
   * A falha conta, não sobe para o agendador, não mexe no instante nem apaga o desvio já apontado,
   * e a rodada seguinte conclui.
   */
  @Test
  void aFailedCheckIsCountedAndTheNextRoundRecovers() {
    disableTheDatabaseTime();
    job.verify();
    double concluded = registry.get(LAST_SUCCESS).gauge().value();

    clock.advance(Duration.ofHours(24));
    catalog.failure = new SQLException("connection lost", "08006");
    job.verify();

    assertThat(registry.get(FAILURES).counter().count()).isEqualTo(1);
    assertThat(registry.get(LAST_SUCCESS).gauge().value()).isEqualTo(concluded);
    assertThat(findings("control_run", "trigger")).isEqualTo(1);

    catalog.failure = null;
    job.verify();
    assertThat(registry.get(FAILURES).counter().count()).isEqualTo(1);
    assertThat(registry.get(LAST_SUCCESS).gauge().value()).isGreaterThan(concluded);
  }

  /** Uma linha por achado, com a tabela e o item, e a contagem da rodada. */
  @Test
  void theLogNamesTheTableAndTheItem() {
    disableTheDatabaseTime();
    catalog.functions.remove("envelope_guard");
    catalog.rules.add(new RuleRow("organization", "r", "any_rule"));
    catalog.roles.add(new RoleRow("app_api", true, false));

    Logger logger = (Logger) LoggerFactory.getLogger(MainTriggerGuard.class.getPackageName());
    ListAppender<ILoggingEvent> log = new ListAppender<>();
    log.start();
    logger.addAppender(log);
    try {
      job.verify();
    } finally {
      logger.detachAppender(log);
    }

    List<String> messages = log.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    assertThat(messages)
        .containsExactly(
            "main_trigger_changed: table control_run fails trigger",
            "main_trigger_changed: table envelope fails trigger_function",
            "main_trigger_changed: table none fails role",
            "main_trigger_changed: table other fails rule",
            "main trigger guard: findings=4");
  }
}
