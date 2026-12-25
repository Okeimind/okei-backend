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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.ClockProvider;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.LifecycleAutoConfiguration;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.Lifecycle;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.Ordered;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * A tentativa única depois do corte, no laço de tarefas do {@code worker}, com a resposta do banco
 * simulada: se a trava estava no futuro e se está livre.
 */
class SchedulerLockRetryTest {

  /** O teto da trava da conferência mais um minuto, e não o prazo de 1 hora configurado. */
  private static final Instant AFTER_THE_CUT =
      ScheduledTasksContext.NOW.plus(Duration.ofMinutes(121));

  private static final String TASK = "audit-anchor-conference";
  private static final String ENDED = "scheduler lock retry ended by the shutdown: task=" + TASK;
  private static final Class<ConfigurableApplicationContext> CONTEXT =
      ConfigurableApplicationContext.class;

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

  /** O laço do {@code worker} com o agendador do Spring e a configuração da aplicação. */
  private ApplicationContextRunner worker() {
    return ScheduledTasksContext.withoutScheduler(dataSource())
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .withConfiguration(
            AutoConfigurations.of(
                LifecycleAutoConfiguration.class, TaskSchedulingAutoConfiguration.class))
        .withPropertyValues(
            "spring.profiles.active=worker", "spring.lifecycle.timeout-per-shutdown-phase=100ms");
  }

  private static ScheduledThreadPoolExecutor executor(ApplicationContext context) {
    return context.getBean(ThreadPoolTaskScheduler.class).getScheduledThreadPoolExecutor();
  }

  private static void await(BooleanSupplier condition) {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (!condition.getAsBoolean()) {
      assertThat(System.nanoTime()).as("condição não atendida em 30 s").isLessThan(deadline);
      LockSupport.parkNanos(Duration.ofMillis(5).toNanos());
    }
  }

  /** Terminado o agendador, com a fila vazia, a tentativa não tem mais como rodar. */
  @Test
  void theShutdownDropsTheRetryThatIsWaiting() {
    worker()
        .run(context -> {
          DailyTask task = context.getBean(DailyTask.class);
          ScheduledThreadPoolExecutor executor = executor(context);
          future = true;
          task.daily();
          assertThat(executor.getQueue())
              .extracting(waiting -> ((Delayed) waiting).getDelay(TimeUnit.SECONDS))
              .as("a tentativa única, ao lado do agendamento diário")
              .filteredOn(seconds -> seconds < Duration.ofHours(23).toSeconds())
              .singleElement(InstanceOfAssertFactories.LONG)
              .isBetween(Duration.ofMinutes(119).toSeconds(), Duration.ofMinutes(121).toSeconds());

          context.close();

          try {
            await(executor::isTerminated);
            assertThat(executor.getQueue()).isEmpty();
            assertThat(task.runs()).isZero();
            assertThat(lines())
                .containsExactly("scheduler lock retry scheduled: task=audit-anchor-conference");
          } finally {
            executor.shutdownNow();
          }
        });
  }

  /** O agendador ainda dispara as adiadas até o fim da parada; a tentativa não começa nela. */
  @Test
  void aRetryDueDuringTheShutdownDoesNotStart() {
    AtomicInteger fired = new AtomicInteger();
    worker()
        .withInitializer(context ->
            context.addApplicationListener(
                new FirstOnClose(() -> {
                  new LockedTaskRetries(context).schedule(TASK, Duration.ZERO);
                  await(() -> executor(context).getCompletedTaskCount() > 0);
                  fired.incrementAndGet();
                })))
        .run(context -> {
          DailyTask task = context.getBean(DailyTask.class);
          free = true;

          context.close();

          assertThat(fired).hasValue(1);
          assertThat(task.runs()).isZero();
          assertThat(lines())
              .containsExactlyInAnyOrder(
                  "scheduler lock retry scheduled: task=audit-anchor-conference", ENDED);
        });
  }

  @Test
  void aRetryInterruptedByTheShutdownIsNotLoggedAsAFailure() {
    CountDownLatch running = new CountDownLatch(1);
    worker()
        .run(context -> {
          ScheduledThreadPoolExecutor executor = executor(context);
          context
              .getBean(DailyTask.class)
              .does(() -> {
                running.countDown();
                try {
                  Thread.sleep(Duration.ofMinutes(2));
                } catch (InterruptedException e) {
                  throw new IllegalStateException("interrupted", e);
                }
              });
          free = true;
          new LockedTaskRetries(context.getSourceApplicationContext(CONTEXT))
              .schedule(TASK, Duration.ZERO);
          assertThat(running.await(30, TimeUnit.SECONDS)).isTrue();

          context.close();

          await(executor::isTerminated);
          assertThat(lines()).contains(ENDED).noneMatch(line -> line.contains("failed"));
        });
  }

  /** Uma tarefa corta a trava com o agendador já fechado: não há onde agendar, nem falha. */
  @Test
  void aCutDuringTheShutdownIsNotLoggedAsAFailure() {
    CutOnStop cut = new CutOnStop();
    worker()
        .withBean(CutOnStop.class, () -> cut)
        .run(context -> {
          ScheduledThreadPoolExecutor executor = executor(context);
          DailyTask task = context.getBean(DailyTask.class);
          cut.action =
              () -> {
                assertThat(executor.isShutdown()).isTrue();
                future = true;
                task.daily();
              };

          context.close();

          assertThat(cut.isRunning()).isFalse();
          assertThat(lines()).containsExactly(ENDED);
        });
  }

  /** Roda antes de o agendador ouvir que o contexto fechou. */
  private record FirstOnClose(Runnable action)
      implements ApplicationListener<ContextClosedEvent>, Ordered {
    @Override
    public void onApplicationEvent(ContextClosedEvent event) {
      action.run();
    }

    @Override
    public int getOrder() {
      return Ordered.HIGHEST_PRECEDENCE;
    }
  }

  /** Para depois de o agendador recusar tarefas e antes de os beans serem destruídos. */
  private static final class CutOnStop implements Lifecycle {
    private volatile Runnable action = () -> {};
    private volatile boolean running = true;

    @Override
    public void start() {}

    @Override
    public void stop() {
      action.run();
      running = false;
    }

    @Override
    public boolean isRunning() {
      return running;
    }
  }
}
