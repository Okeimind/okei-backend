package io.github.okeimind.ops.internal.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobHandler;
import io.github.okeimind.tenancy.TenantContext;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A ordem dos tipos numa passada do laço, com a fila simulada. */
class JobTypeOrderTest {

  private static final String OTP = "notifications.send_otp";

  /** Tipos que vêm antes e depois do envio do código na ordem alfabética, em ordem embaralhada. */
  private static final List<String> REGISTERED =
      List.of("webhooks.deliver", "sealing.seal", OTP, "anchors.stamp", "envelopes.conclude");

  private static final List<String> EXPECTED =
      List.of(OTP, "anchors.stamp", "envelopes.conclude", "sealing.seal", "webhooks.deliver");

  private final JobStore store = mock(JobStore.class);
  private final List<String> claimed = new ArrayList<>();

  @Test
  void theFixedListHasOnlyTheOneTimeCode() {
    assertThat(JobTypeOrder.FIRST).containsExactly("notifications.send_otp");
  }

  @Test
  void eachPassClaimsTheOneTimeCodeFirstAndTheOthersInAlphabeticalOrder() {
    runner(REGISTERED).runOnce();

    assertThat(claimed).containsExactlyElementsOf(EXPECTED);
  }

  @Test
  void theOrderOfRegistrationDoesNotMatter() {
    runner(REGISTERED.reversed()).runOnce();

    assertThat(claimed).containsExactlyElementsOf(EXPECTED);
  }

  @Test
  void drainFollowsTheSameOrder() {
    runner(REGISTERED.reversed()).drain(new JobStop(Duration.ofSeconds(1), System::nanoTime));

    assertThat(claimed).containsExactlyElementsOf(EXPECTED);
  }

  @Test
  void aListedTypeWithoutHandlerIsNotClaimed() {
    runner(List.of("webhooks.deliver", "anchors.stamp")).runOnce();

    assertThat(claimed).containsExactly("anchors.stamp", "webhooks.deliver");
  }

  private JobRunner runner(List<String> types) {
    when(store.claim(anyString(), anyInt(), any()))
        .thenAnswer(invocation -> {
          claimed.add(invocation.getArgument(0));
          return List.of();
        });
    return new JobRunner(
        store,
        mock(TenantContext.class),
        types.stream().map(JobTypeOrderTest::handler).toList(),
        Clock.fixed(Instant.parse("2026-12-12T10:00:00Z"), ZoneOffset.UTC),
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
      public void handle(Job job) {
        throw new AssertionError("no job was claimed");
      }
    };
  }
}
