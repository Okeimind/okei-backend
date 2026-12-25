package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.okeimind.ops.jobs.ScheduledTasksContext;
import io.github.okeimind.ops.jobs.ScheduledTasksContext.DailyTask;
import io.github.okeimind.ops.jobs.ScheduledTasksContext.Once;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.ClockProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/**
 * A tentativa única depois do corte, no laço de tarefas do {@code worker}, com a resposta do banco
 * simulada: se a trava estava no futuro e se está livre.
 */
class SchedulerLockRetryTest {

  /** O teto da trava da conferência mais um minuto, e não o prazo de 1 hora configurado. */
  private static final Instant AFTER_THE_CUT =
      ScheduledTasksContext.NOW.plus(Duration.ofMinutes(121));

  private final ScheduledTasksContext tasks = new ScheduledTasksContext();
  private final Logger logger = (Logger) LoggerFactory.getLogger(LockedTaskRetries.class);
  private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

  private volatile boolean future;
  private volatile boolean free;

  @BeforeEach
  void captureTheLog() {
    logged.start();
    logger.addAppender(logged);
  }

  @AfterEach
  void restore() {
    logger.detachAppender(logged);
    ClockProvider.setClock(Clock.systemUTC());
  }

  private DataSource dataSource() {
    try {
      Connection connection = mock(Connection.class, RETURNS_DEEP_STUBS);
      when(connection.getMetaData().getDatabaseProductName()).thenReturn("PostgreSQL");
      when(connection.prepareStatement(anyString()))
          .thenAnswer(call -> {
            boolean cut = call.getArgument(0, String.class).contains("AND lock_until >");
            PreparedStatement statement = mock(PreparedStatement.class);
            when(statement.executeUpdate()).thenReturn((cut ? future : free) ? 1 : 0);
            return statement;
          });
      DataSource dataSource = mock(DataSource.class);
      when(dataSource.getConnection()).thenReturn(connection);
      return dataSource;
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private List<String> lines() {
    assertThat(logged.list).allMatch(event -> event.getThrowableProxy() == null);
    return logged.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
  }

  @Test
  void theCutLockIsTriedOnceAfterItsNewTermAndTheTaskRuns() {
    tasks
        .runner(dataSource())
        .run(context -> {
          DailyTask task = context.getBean(DailyTask.class);
          future = true;
          task.daily();
          assertThat(task.runs()).isZero();
          assertThat(tasks.once).extracting(Once::at).containsExactly(AFTER_THE_CUT);
          assertThat(lines())
              .containsExactly("scheduler lock retry scheduled: task=audit-anchor-conference");

          future = false;
          free = true;
          tasks.once.getFirst().run().run();

          assertThat(task.runs()).isEqualTo(1);
          assertThat(tasks.once).as("concluiu, e nada mais é agendado").hasSize(1);
          // O agendamento normal foi pedido uma vez, na subida, com o intervalo dele
          verify(tasks.scheduler)
              .scheduleWithFixedDelay(
                  any(Runnable.class), any(Instant.class), eq(Duration.ofDays(1)));
        });
  }

  /** A tentativa única não agenda outra, nem quando ela mesma corta a trava de novo. */
  @Test
  void aRetryThatFindsTheLockTakenAgainIsNotRepeated() {
    tasks
        .runner(dataSource())
        .run(context -> {
          DailyTask task = context.getBean(DailyTask.class);
          future = true;
          task.daily();

          tasks.once.getFirst().run().run();
          assertThat(tasks.once).as("cortou de novo").hasSize(1);
          assertThat(task.runs()).isZero();

          // Uma tentativa posterior do agendamento normal, com outro corte, tem a dela
          task.daily();
          assertThat(tasks.once).hasSize(2);
          future = false;
          tasks.once.getLast().run().run();
          assertThat(tasks.once).as("trava tomada, sem corte").hasSize(2);
          assertThat(task.runs()).isZero();
        });
  }

  @Test
  void twoCutsBeforeTheRetryScheduleOnlyOne() {
    tasks
        .runner(dataSource())
        .run(context -> {
          future = true;
          context.getBean(DailyTask.class).daily();
          context.getBean(DailyTask.class).daily();

          assertThat(tasks.once).hasSize(1);
        });
  }

  /** O corte feito pela rodada da subida também leva ao método do agendamento. */
  @Test
  void aCutByAnotherMethodOfTheTaskRetriesTheScheduledOne() {
    tasks
        .runner(dataSource())
        .run(context -> {
          DailyTask task = context.getBean(DailyTask.class);
          future = true;
          task.atStartup();
          future = false;
          free = true;

          tasks.once.getFirst().run().run();

          assertThat(task.runs()).isEqualTo(1);
        });
  }

  @Test
  void aRetryThatThrowsIsLoggedByItsClassAndAnotherCutCanBeRetried() {
    tasks
        .runner(dataSource())
        .run(context -> {
          DailyTask task = context.getBean(DailyTask.class);
          task.does(() -> {
            throw new IllegalStateException("secret detail");
          });
          future = true;
          task.daily();
          future = false;
          free = true;
          tasks.once.getFirst().run().run();
          assertThat(lines())
              .last()
              .isEqualTo(
                  "scheduler lock retry failed: task=audit-anchor-conference"
                      + " failure=java.lang.IllegalStateException");

          future = true;
          free = false;
          task.daily();
          assertThat(tasks.once).hasSize(2);
        });
  }

  /** Sem como agendar, a tentativa se perde com uma linha no log, e quem chamou segue. */
  @Test
  void withoutASchedulerTheTaskIsSkippedAsBefore() {
    ScheduledTasksContext.withoutScheduler(dataSource())
        .run(context -> {
          future = true;
          context.getBean(DailyTask.class).daily();

          assertThat(lines())
              .singleElement()
              .asString()
              .startsWith("scheduler lock retry failed: task=audit-anchor-conference")
              .endsWith("NoSuchBeanDefinitionException");
        });
  }
}
