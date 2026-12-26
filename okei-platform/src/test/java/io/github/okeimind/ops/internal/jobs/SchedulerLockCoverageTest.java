package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Toda tarefa com trava passa pelo limite: há um só {@link LockProvider} no código de produção, o
 * do {@code worker}, e ele é o invólucro. A lista das tarefas está fixa aqui.
 */
class SchedulerLockCoverageTest {

  /** Nome da trava, que é o rótulo da métrica, e os métodos que a tomam. */
  private static final Map<String, Set<String>> LOCKED =
      Map.of(
          "audit-anchor", Set.of("AnchorJob.checkpoint"),
          "audit-anchor-conference",
              Set.of("AnchorConferenceJob.confer", "AnchorConferenceJob.conferAtStartup"),
          "keystore-rewrite", Set.of("KeyMaintenanceSchedules.rewriteSignerKeys"),
          "destruction-verifier",
              Set.of(
                  "KeyMaintenanceSchedules.verifyDestructions",
                  "KeyMaintenanceSchedules.verifyDestructionsAtStartup"),
          "main-trigger-guard", Set.of("MainTriggerGuardJob.verify"));

  private static JavaClasses production;

  @BeforeAll
  static void importProduction() {
    production =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("io.github.okeimind");
  }

  private static List<JavaMethod> annotated(Class<? extends java.lang.annotation.Annotation> type) {
    return production.stream()
        .flatMap(owner -> owner.getMethods().stream())
        .filter(method -> method.isAnnotatedWith(type))
        .toList();
  }

  private static String name(JavaMethod method) {
    return method.getOwner().getSimpleName() + "." + method.getName();
  }

  @Test
  void theLockedTasksAreTheListedOnesAndEachDeclaresItsLongestRun() {
    Map<String, Set<String>> found = new TreeMap<>();
    for (JavaMethod method : annotated(SchedulerLock.class)) {
      SchedulerLock lock = method.getAnnotationOfType(SchedulerLock.class);
      assertThat(lock.lockAtMostFor()).as(name(method)).isNotBlank();
      found.computeIfAbsent(lock.name(), any -> new TreeSet<>()).add(name(method));
    }

    assertThat(found).isEqualTo(LOCKED);
  }

  /** O corte tem um teto para cada tarefa com trava, e nenhum a mais. */
  @Test
  void everyLockedTaskHasACeiling() {
    assertThat(SchedulerLocks.CEILINGS)
        .isEqualTo(
            Map.of(
                "audit-anchor", Duration.ofMinutes(15),
                "audit-anchor-conference", Duration.ofHours(2),
                "keystore-rewrite", Duration.ofMinutes(30),
                "destruction-verifier", Duration.ofMinutes(30),
                "main-trigger-guard", Duration.ofMinutes(10)))
        .containsOnlyKeys(LOCKED.keySet());
  }

  /** Cada tarefa tem um só método agendado, que é o que a tentativa única roda. */
  @Test
  void everyLockedTaskHasOneScheduledMethod() {
    assertThat(
            annotated(Scheduled.class).stream()
                .map(method -> method.getAnnotationOfType(SchedulerLock.class).name()))
        .containsExactlyInAnyOrderElementsOf(LOCKED.keySet());
  }

  @Test
  void everyScheduledTaskTakesALock() {
    assertThat(annotated(Scheduled.class))
        .isNotEmpty()
        .allMatch(method -> method.isAnnotatedWith(SchedulerLock.class));
  }

  @Test
  void theOnlyLockProviderOfTheProductionCodeIsTheLimitedOne() {
    assertThat(
            production.stream()
                .filter(type -> type.isAssignableTo(LockProvider.class))
                .map(JavaClass::getName)
                .collect(Collectors.toSet()))
        .containsExactly(SchedulerLocks.LimitedLocks.class.getName());
    assertThat(
            annotated(Bean.class).stream()
                .filter(method -> method.getRawReturnType().isAssignableTo(LockProvider.class))
                .map(SchedulerLockCoverageTest::name))
        .containsExactly("JobsBackgroundAutoConfiguration.schedulerLockProvider");
    assertThat(
            production.stream()
                .flatMap(type -> type.getConstructorCallsFromSelf().stream())
                .filter(call -> call.getTargetOwner().isAssignableTo(LockProvider.class))
                .map(call -> call.getOriginOwner().getName())
                .collect(Collectors.toSet()))
        .containsExactly(SchedulerLocks.class.getName());
  }

  @Test
  void theWorkerTakesItsLocksThroughTheLimitAndOnlyWithTheJobsEnabled() {
    ApplicationContextRunner runner =
        new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JobsBackgroundAutoConfiguration.class))
            .withBean(JobRunner.class, () -> mock(JobRunner.class))
            .withBean(
                JobProperties.class,
                () ->
                    new JobProperties(
                        true,
                        Duration.ofMinutes(5),
                        10,
                        Duration.ofHours(1),
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(10),
                        Duration.ofHours(1),
                        0.2,
                        8))
            .withBean(DataSource.class, () -> mock(DataSource.class))
            .withBean(Clock.class, Clock::systemUTC);
    runner
        .withPropertyValues("okei.jobs.enabled=true")
        .run(context ->
            assertThat(context.getBean(LockProvider.class))
                .isExactlyInstanceOf(SchedulerLocks.LimitedLocks.class));
    runner.run(context -> assertThat(context).doesNotHaveBean(LockProvider.class));
  }
}
