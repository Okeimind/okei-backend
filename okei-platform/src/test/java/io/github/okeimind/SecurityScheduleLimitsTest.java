package io.github.okeimind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeout;

import io.github.okeimind.ops.internal.guard.MainTriggerGuardJob;
import io.github.okeimind.ops.internal.jobs.SchedulerLocks;
import io.github.okeimind.privacy.internal.keys.KeyMaintenanceSchedules;
import io.github.okeimind.shared.MutableClock;
import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.Environment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.scheduling.support.CronExpression;

/**
 * Os pisos e os tetos dos agendamentos de segurança, um caso por propriedade e por limite, com a
 * tabela fixa aqui, sem ler a do código. Fora do modo local, o valor um passo além do limite é
 * recusado com o nome da propriedade e o limite na mensagem, sem o valor; o limite exato passa. No
 * modo local, tudo passa.
 */
class SecurityScheduleLimitsTest {

  private static final String INTERVAL = "okei.audit.anchor.interval";
  private static final String LOCK = "okei.audit.anchor.lock-at-most-for";
  private static final String CONFERENCE = "okei.audit.anchor.conference-interval";
  private static final String CONFERENCE_LOCK = "okei.audit.anchor.conference-lock-at-most-for";
  private static final String GAP = "okei.audit.verify.gap-limit";
  private static final String STAMP_DELAY = "okei.audit.verify.max-stamp-delay";
  private static final String RETRY = "okei.keystore.rewrite.retry-interval";
  private static final String LOCK_TIMEOUT = "okei.keystore.rewrite.lock-timeout";
  private static final String TRIGGERS = "okei.main-trigger-guard.interval";
  private static final String STARTUP_RETRY = "okei.security.control.startup-retry-interval";
  private static final String REWRITE = "okei.keystore.rewrite.cron";
  private static final String VERIFIER = "okei.privacy.destruction-verifier.cron";

  /** Um domingo, fora de virada de hora, dia ou mês. */
  private final MutableClock clock =
      new MutableClock(Instant.parse("2026-12-13T10:07:03.123456Z"), ZoneOffset.UTC);

  private void start(Environment environment) {
    DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
    beans.registerSingleton("clock", clock);
    new WorkerStartupCheck(beans, environment).postProcessBeanFactory(beans);
  }

  private static MockEnvironment production(String property, String value) {
    return new MockEnvironment()
        .withProperty("okei.environment", "production")
        .withProperty(property, value);
  }

  private void assertRefused(String property, String value, String... limits) {
    assertThatThrownBy(() -> start(production(property, value)))
        .as(property + "=" + value)
        .isExactlyInstanceOf(IllegalStateException.class)
        .hasNoCause()
        .hasMessageStartingWith("Refusing to start: " + property + " must be ")
        .satisfies(refusal ->
            List.of(limits).forEach(limit -> assertThat(refusal).hasMessageContaining(limit)));
  }

  private void assertStarts(String property, String value) {
    assertThatCode(() -> start(production(property, value)))
        .as(property + "=" + value)
        .doesNotThrowAnyException();
  }

  // Durações

  /**
   * Propriedade, limite exato, um passo além dele e o limite como sai na mensagem. O passo é de um
   * milissegundo, e de um microssegundo no piso do prazo da trava: menos de 1 ms chegaria ao
   * servidor como zero, que desliga o prazo.
   */
  static Stream<Arguments> durationLimits() {
    return Stream.of(
        Arguments.of(INTERVAL, "10s", "9999ms", "between PT10S and PT1M"),
        Arguments.of(INTERVAL, "1m", "60001ms", "between PT10S and PT1M"),
        Arguments.of(LOCK, "15m", "900001ms", "at most PT15M"),
        Arguments.of(CONFERENCE, "1h", "3599999ms", "between PT1H and PT24H"),
        Arguments.of(CONFERENCE, "1d", "86400001ms", "between PT1H and PT24H"),
        Arguments.of(CONFERENCE_LOCK, "2h", "7200001ms", "at most PT2H"),
        Arguments.of(GAP, "75m", "4500001ms", "at most PT1H15M"),
        Arguments.of(STAMP_DELAY, "5m", "300001ms", "at most PT5M"),
        Arguments.of(RETRY, "1m", "59999ms", "between PT1M and PT1H"),
        Arguments.of(RETRY, "1h", "3600001ms", "between PT1M and PT1H"),
        Arguments.of(LOCK_TIMEOUT, "1ms", "999us", "between PT0.001S and PT5S"),
        Arguments.of(LOCK_TIMEOUT, "5s", "5001ms", "between PT0.001S and PT5S"),
        Arguments.of(TRIGGERS, "1h", "3599999ms", "between PT1H and PT24H"),
        Arguments.of(TRIGGERS, "1d", "86400001ms", "between PT1H and PT24H"),
        Arguments.of(STARTUP_RETRY, "1m", "59999ms", "between PT1M and PT1H"),
        Arguments.of(STARTUP_RETRY, "1h", "3600001ms", "between PT1M and PT1H"));
  }

  @ParameterizedTest(name = "{0}: {1} sobe, {2} não")
  @MethodSource("durationLimits")
  void theExactLimitStartsAndOneStepBeyondIsRefused(
      String property, String exact, String beyond, String limit) {
    assertStarts(property, exact);
    assertRefused(property, beyond, limit);
    assertThatThrownBy(() -> start(production(property, beyond)))
        .hasMessageNotContaining(beyond)
        .hasMessageNotContaining(beyond.replace("ms", ""));
  }

  /**
   * Zero, negativo, enorme, sem unidade (que conta em milissegundos), maior que o tipo, ilegível e
   * vazio: nenhum vira o padrão nem o limite mais próximo.
   */
  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        INTERVAL,
        LOCK,
        CONFERENCE,
        CONFERENCE_LOCK,
        GAP,
        STAMP_DELAY,
        RETRY,
        LOCK_TIMEOUT,
        TRIGGERS,
        STARTUP_RETRY
      })
  void noOddValueIsAcceptedOrCorrected(String property) {
    for (String value :
        new String[] {
          "0",
          "0s",
          "PT0S",
          "-1",
          "-1m",
          "PT-1M",
          "P3650D",
          "3650d",
          "P999999999999D",
          "99999999999999999999",
          "9999999999999999d",
          "forever",
          "1 minute",
          "",
          "   ",
          "-"
        }) {
      assertRefused(property, value);
    }
    assertThatThrownBy(() -> start(production(property, "P3650D")))
        .hasMessageNotContaining("P3650D")
        .hasMessageNotContaining("3650");
  }

  @Test
  void aNumberWithoutAUnitCountsAsMillisecondsAndTheMessageSaysSo() {
    assertRefused(INTERVAL, "60", "a number without a unit counts as milliseconds");
    assertRefused(CONFERENCE, "24");
    assertStarts(INTERVAL, "60000");
  }

  @Test
  void absentPropertiesStartWithTheDefaultsAndEveryProblemIsNamed() {
    assertThatCode(
            () -> start(new MockEnvironment().withProperty("okei.environment", "production")))
        .doesNotThrowAnyException();

    MockEnvironment two = production(INTERVAL, "2m").withProperty(REWRITE, "-");
    assertThatThrownBy(() -> start(two))
        .hasMessageContaining(INTERVAL + " must be ")
        .hasMessageContaining(REWRITE + " must be ")
        .hasMessageNotContaining(CONFERENCE);
  }

  /** A mesma propriedade escrita como variável de ambiente ou em outra grafia também é lida. */
  @ParameterizedTest
  @CsvSource({
    "OKEI_AUDIT_ANCHOR_CONFERENCE_INTERVAL," + CONFERENCE,
    "OKEI_AUDIT_ANCHOR_CONFERENCEINTERVAL," + CONFERENCE,
    "OKEI_AUDIT_VERIFY_GAPLIMIT," + GAP,
    "OKEI_KEYSTORE_REWRITE_RETRYINTERVAL," + RETRY,
    "OKEI_KEYSTORE_REWRITE_LOCKTIMEOUT," + LOCK_TIMEOUT,
    "OKEI_MAINTRIGGERGUARD_INTERVAL," + TRIGGERS,
    "OKEI_SECURITY_CONTROL_STARTUPRETRYINTERVAL," + STARTUP_RETRY,
    "OKEI_PRIVACY_DESTRUCTIONVERIFIER_CRON," + VERIFIER
  })
  void theValueIsReadFromTheEnvironmentVariableToo(String variable, String property) {
    StandardEnvironment environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .replace(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                Map.of("OKEI_ENVIRONMENT", "production", variable, "P3650D")));
    ConfigurationPropertySources.attach(environment);

    assertThatThrownBy(() -> start(environment)).hasMessageContaining(property + " must be ");
  }

  // Cron

  /** Propriedade, expressões que sobem e expressões recusadas. */
  static Stream<Arguments> crons() {
    String[] off = {
      "-", "", "   ", "every hour", "0 0 0 30 2 *", "0 0 0 1 * *", "@monthly", "@yearly"
    };
    return Stream.of(
        Arguments.of(
            REWRITE,
            "PT1H",
            new String[] {
              "0 */15 * * * *", "0 0 * * * *", "@hourly", "* * * * * *", "* 0-20 * * * *"
            },
            Stream.concat(Stream.of(off), Stream.of("0 0 */2 * * *", "0 0 8-18 * * *", "@daily"))
                .toArray(String[]::new)),
        Arguments.of(
            VERIFIER,
            "PT24H",
            new String[] {"0 30 3 * * *", "0 0 0 * * *", "@daily", "0 0 */2 * * *", "@hourly"},
            Stream.concat(
                    Stream.of(off), Stream.of("0 0 3 * * MON-SAT", "0 0 3 */2 * *", "@weekly"))
                .toArray(String[]::new)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("crons")
  void theCronIsMeasuredByTheLargestGapBetweenTwoRuns(
      String property, String largestGap, String[] accepted, String[] refused) {
    for (String expression : accepted) {
      assertStarts(property, expression);
    }
    for (String expression : refused) {
      assertRefused(property, expression, "at most " + largestGap, "next 366 days");
      if (expression.strip().length() > 1) {
        assertThatThrownBy(() -> start(production(property, expression)))
            .hasMessageNotContaining(expression);
      }
    }
  }

  /**
   * A expressão mensal é recusada em qualquer dia do mês, inclusive na véspera e na hora do
   * disparo, quando o próximo está perto.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "2026-12-31T23:59:59.500Z",
        "2027-01-01T00:00:00Z",
        "2027-01-01T00:00:00.000001Z",
        "2026-12-31T00:30:00Z",
        "2027-01-15T12:00:00Z"
      })
  void aMonthlyCronIsRefusedOnAnyDay(String now) {
    clock.set(Instant.parse(now));
    assertRefused(REWRITE, "0 0 0 1 * *");
    assertRefused(VERIFIER, "0 0 0 1 * *");
    assertStarts(REWRITE, "0 0 * * * *");
    assertStarts(VERIFIER, "0 30 3 * * *");
  }

  /**
   * Um mês só, parte do mês, o último dia, o mês sem o dia 29, o ano sem fevereiro e a semana sem
   * um dia: o intervalo que falta aparece na janela em qualquer dia de subida, inclusive quando a
   * expressão ainda dispara todo dia.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "2026-12-13T10:07:03.123456Z",
        "2027-01-01T00:00:00Z",
        "2027-01-02T12:00:00Z",
        "2027-01-10T12:00:00Z",
        "2027-03-01T12:00:00.500Z",
        "2028-02-01T12:00:00Z"
      })
  void aCronThatSkipsPartOfTheYearIsRefusedOnAnyDay(String now) {
    clock.set(Instant.parse(now));
    for (String expression :
        new String[] {
          "0 30 3 * 1 *",
          "0 30 3 1-20 * *",
          "0 30 3 1-28 * *",
          "0 30 3 1-28,30,31 * *",
          "0 30 3 L * *",
          "0 30 3 * 1,3-12 *",
          "0 30 3 * * MON-SAT",
          "0 30 3 29 2 *"
        }) {
      assertRefused(VERIFIER, expression, "next 366 days");
    }
    for (String expression :
        new String[] {"0 0 * * 1 *", "0 0 * 1-20 * *", "0 0 * L * *", "* * * * 1 *"}) {
      assertRefused(REWRITE, expression, "next 366 days");
    }
    assertStarts(VERIFIER, "0 30 3 * * *");
    assertStarts(REWRITE, "0 */15 * * * *");
  }

  /**
   * A conferência salta disparos dentro do prazo. O resultado é o mesmo de percorrer um por um,
   * inclusive nas expressões de vários disparos juntos com um intervalo no limite ou logo acima.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "0 0 * * * *",
        "0 0,59 * * * *",
        "0 */7 * * * *",
        "30 0-20 * * * *",
        "0 0-5 */2 * * *",
        "0 0 0-22 * * *",
        "0 30 3 * * *",
        "0 0 3,4 * * *",
        "0 0 0,12 * * *",
        "0 0 6-18 * * *",
        "0 0 3 1-30 * *",
        "0 0 3 * 2-12 *",
        "0 0 0 * * SUN,TUE,WED,THU,FRI,SAT"
      })
  void skippingRunsGivesTheSameAnswerAsVisitingEveryRun(String expression) {
    assertThat(starts(REWRITE, expression)).isEqualTo(largestGap(expression, Duration.ofHours(1)));
    assertThat(starts(VERIFIER, expression)).isEqualTo(largestGap(expression, Duration.ofDays(1)));
  }

  /** De segundo em segundo são mais de 31 milhões de disparos na janela, e a subida não os paga. */
  @Test
  void aCronThatFiresEverySecondDoesNotDelayTheStart() {
    assertTimeout(
        Duration.ofSeconds(10),
        () -> {
          assertStarts(REWRITE, "* * * * * *");
          assertStarts(VERIFIER, "* * * * * *");
        });
  }

  private boolean starts(String property, String expression) {
    try {
      start(production(property, expression));
      return true;
    } catch (IllegalStateException e) {
      return false;
    }
  }

  /** Percorre todos os disparos de 366 dias e diz se nenhum intervalo passa do teto. */
  private boolean largestGap(String expression, Duration ceiling) {
    CronExpression cron = CronExpression.parse(expression);
    ZonedDateTime last = clock.instant().atZone(ZoneOffset.UTC);
    ZonedDateTime end = last.plusDays(366);
    while (last.isBefore(end)) {
      ZonedDateTime next = cron.next(last);
      if (next == null || Duration.between(last, next).compareTo(ceiling) > 0) {
        return false;
      }
      last = next;
    }
    return true;
  }

  // Modo local

  @Test
  void inTheLocalModeEveryValueIsFree() {
    MockEnvironment local = new MockEnvironment();
    local.setActiveProfiles("worker", "test");
    local.setProperty("okei.environment", "test");
    for (String property :
        new String[] {
          INTERVAL, LOCK, CONFERENCE, CONFERENCE_LOCK, GAP, STAMP_DELAY, RETRY, LOCK_TIMEOUT
        }) {
      local.setProperty(property, "P3650D");
    }
    local.setProperty(REWRITE, "-");
    local.setProperty(VERIFIER, "-");

    assertThatCode(() -> start(local)).doesNotThrowAnyException();

    local.setProperty("okei.environment", "production");
    assertThatThrownBy(() -> start(local))
        .hasMessageContaining(INTERVAL)
        .hasMessageContaining(VERIFIER);
  }

  /** Sem {@code cron} configurado, o relógio nem é pedido: ele não nasce antes da hora. */
  @Test
  void theClockIsAskedForOnlyWithACron() {
    DefaultListableBeanFactory withoutClock = new DefaultListableBeanFactory();
    WorkerStartupCheck check = new WorkerStartupCheck(withoutClock, production(INTERVAL, "30s"));

    assertThatCode(() -> check.postProcessBeanFactory(withoutClock)).doesNotThrowAnyException();
  }

  /**
   * O corte da trava de cada tarefa usa o teto que a subida cobra da propriedade dela, ou a
   * constante da anotação. Menor que ele, o corte pegaria a trava legítima de outra instância.
   */
  @Test
  void theLockOfEachTaskIsCutAtTheCeilingOfItsProperty() {
    Map<String, Duration> ceilings =
        SecurityScheduleLimits.DURATIONS.stream()
            .collect(
                Collectors.toMap(
                    SecurityScheduleLimits.DurationLimit::property,
                    SecurityScheduleLimits.DurationLimit::ceiling));
    assertThat(SchedulerLocks.CEILINGS)
        .containsEntry("audit-anchor", ceilings.get("okei.audit.anchor.lock-at-most-for"))
        .containsEntry(
            "audit-anchor-conference",
            ceilings.get("okei.audit.anchor.conference-lock-at-most-for"));
    Set<String> fixed = new TreeSet<>();
    for (Method method :
        Stream.of(KeyMaintenanceSchedules.class, MainTriggerGuardJob.class)
            .flatMap(type -> Stream.of(type.getDeclaredMethods()))
            .toList()) {
      SchedulerLock lock = method.getAnnotation(SchedulerLock.class);
      if (lock != null) {
        fixed.add(lock.name());
        assertThat(SchedulerLocks.CEILINGS)
            .containsEntry(lock.name(), Duration.parse(lock.lockAtMostFor()));
      }
    }
    assertThat(fixed)
        .containsExactly("destruction-verifier", "keystore-rewrite", "main-trigger-guard");
  }
}
