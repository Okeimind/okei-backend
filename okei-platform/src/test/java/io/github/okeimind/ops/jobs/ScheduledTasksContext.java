package io.github.okeimind.ops.jobs;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.okeimind.ops.internal.jobs.JobProperties;
import io.github.okeimind.ops.internal.jobs.JobRunner;
import io.github.okeimind.ops.internal.jobs.JobsBackgroundAutoConfiguration;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * O laço de tarefas do {@code worker} com a trava de verdade, uma tarefa diária de teste no lugar
 * da conferência e um agendador que só guarda o que lhe pedem: quem roda é o teste.
 */
public final class ScheduledTasksContext {

  static final String TASK = "audit-anchor-conference";

  /** A hora do agendador, longe da do relógio da aplicação. */
  public static final Instant NOW = Instant.parse("2026-12-24T03:30:00.5Z");

  /** Um pedido de rodada única ao agendador. */
  public record Once(Instant at, Runnable run) {}

  /** Uma tarefa diária, com o método do agendamento e o da subida, sob a mesma trava. */
  public static class DailyTask {
    private final AtomicInteger runs = new AtomicInteger();
    private volatile Runnable action = () -> {};

    /** Por método, e não pelo campo: o bean é um proxy da trava. */
    public int runs() {
      return runs.get();
    }

    public void does(Runnable action) {
      this.action = action;
    }

    @Scheduled(fixedDelayString = "PT24H", initialDelayString = "PT24H")
    @SchedulerLock(name = TASK, lockAtMostFor = "PT1H")
    public void daily() {
      runs.incrementAndGet();
      action.run();
    }

    @SchedulerLock(name = TASK, lockAtMostFor = "PT1H")
    public void atStartup() {
      throw new AssertionError("only the scheduled method is retried");
    }
  }

  public final List<Once> once = new CopyOnWriteArrayList<>();
  public final TaskScheduler scheduler = mock(TaskScheduler.class);

  public ApplicationContextRunner runner(DataSource dataSource) {
    when(scheduler.getClock()).thenReturn(Clock.fixed(NOW, ZoneOffset.UTC));
    when(scheduler.schedule(any(Runnable.class), any(Instant.class)))
        .thenAnswer(call -> {
          once.add(new Once(call.getArgument(1), call.getArgument(0)));
          return null;
        });
    return withoutScheduler(dataSource).withBean(TaskScheduler.class, () -> scheduler);
  }

  public static ApplicationContextRunner withoutScheduler(DataSource dataSource) {
    return new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(JobsBackgroundAutoConfiguration.class))
        .withPropertyValues("okei.jobs.enabled=true")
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
        .withBean(
            "dataSource", DataSource.class, () -> dataSource, bean -> bean.setDestroyMethodName(""))
        .withBean(Clock.class, Clock::systemUTC)
        .withBean(DailyTask.class);
  }
}
