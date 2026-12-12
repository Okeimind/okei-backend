package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

class JobRunnerTest {

  @Test
  void registersOneHandlerPerType() {
    JobRunner runner = runner(handler("notifications.send"), handler("sealing.seal"));

    assertThat(runner.types()).containsExactlyInAnyOrder("notifications.send", "sealing.seal");
  }

  @Test
  void refusesTwoHandlersForTheSameType() {
    assertThatThrownBy(() -> runner(handler("notifications.send"), handler("notifications.send")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("notifications.send");
  }

  @Test
  void refusesAHandlerWithAnInvalidType() {
    assertThatThrownBy(() -> runner(handler("Notifications Send")))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void refusesToRunATypeWithoutHandler() {
    JobRunner runner = runner(handler("notifications.send"));

    assertThatThrownBy(() -> runner.runOnce("sealing.seal"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static JobRunner runner(JobHandler... handlers) {
    return new JobRunner(
        mock(JobStore.class),
        mock(TransactionTemplate.class),
        List.of(handlers),
        Clock.systemUTC(),
        new Backoff(Duration.ofSeconds(1), Duration.ofSeconds(2), 0.0, () -> 0.0),
        10,
        Duration.ofMinutes(1));
  }

  private static JobHandler handler(String type) {
    return new JobHandler() {
      @Override
      public String type() {
        return type;
      }

      @Override
      public void handle(Job job) {}
    };
  }
}
