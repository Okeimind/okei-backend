package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import javax.management.ObjectName;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Recusas antes da autenticação: uma linha por motivo e por intervalo, só com a contagem. */
class SignerHandshakeLogTest {

  private final LogCapture capture = new LogCapture();
  private final List<Runnable> timers = new ArrayList<>();
  private final List<Duration> intervals = new ArrayList<>();
  private long now = Long.MAX_VALUE - 1_000;
  private boolean timerFails;
  private final HandshakeRefusals refusals =
      new HandshakeRefusals(
          new SignerEvents(SealEnvironment.SANDBOX),
          (interval, task) -> {
            intervals.add(interval);
            timers.add(task);
            if (timerFails) {
              throw new OutOfMemoryError("unable to create native thread");
            }
          },
          () -> now);

  @AfterEach
  void stop() {
    capture.close();
  }

  private void count(HandshakeRefusal reason, int times) {
    for (int i = 0; i < times; i++) {
      refusals.count(reason);
    }
  }

  private void endIntervals() {
    now += Duration.ofSeconds(60).toNanos();
    List<Runnable> due = List.copyOf(timers);
    timers.clear();
    due.forEach(Runnable::run);
  }

  private static String line(HandshakeRefusal reason, int count) {
    return "event=handshakes_refused environment=sandbox reason=" + reason + " count=" + count;
  }

  @Test
  void eachReasonHasOneLinePerInterval() {
    count(HandshakeRefusal.ADDRESS_LIMIT, 1_000);
    count(HandshakeRefusal.HANDSHAKE_LIMIT, 3);
    assertThat(capture.lines)
        .containsExactly(
            line(HandshakeRefusal.ADDRESS_LIMIT, 1), line(HandshakeRefusal.HANDSHAKE_LIMIT, 1));
    assertThat(intervals).containsOnly(Duration.ofSeconds(60));

    capture.lines.clear();
    endIntervals();
    assertThat(capture.lines)
        .containsExactly(
            line(HandshakeRefusal.ADDRESS_LIMIT, 999), line(HandshakeRefusal.HANDSHAKE_LIMIT, 2));

    capture.lines.clear();
    count(HandshakeRefusal.ADDRESS_LIMIT, 5);
    assertThat(capture.lines).isEmpty();
    endIntervals();
    assertThat(capture.lines).containsExactly(line(HandshakeRefusal.ADDRESS_LIMIT, 5));
  }

  @Test
  void aQuietIntervalHasNoLineAndTheNextRefusalIsWrittenAtOnce() {
    count(HandshakeRefusal.HANDSHAKE_TIMEOUT, 1);
    capture.lines.clear();

    endIntervals();
    assertThat(capture.lines).isEmpty();
    assertThat(timers).isEmpty();

    count(HandshakeRefusal.HANDSHAKE_TIMEOUT, 1);
    assertThat(capture.lines).containsExactly(line(HandshakeRefusal.HANDSHAKE_TIMEOUT, 1));
  }

  /**
   * Como o {@code ScheduledThreadPoolExecutor} sem thread: recusa o agendamento e guarda a tarefa.
   * As linhas continuam uma por intervalo, durante a falta e depois dela.
   */
  @Test
  void aTimerThatFailsDoesNotMultiplyTheLines() {
    timerFails = true;
    for (int i = 0; i < 50; i++) {
      try {
        refusals.count(HandshakeRefusal.HANDSHAKE_LIMIT);
      } catch (OutOfMemoryError e) {
        // O servidor conta e segue.
      }
    }
    timerFails = false;
    assertThat(capture.lines).containsExactly(line(HandshakeRefusal.HANDSHAKE_LIMIT, 1));

    for (int interval = 0; interval < 3; interval++) {
      capture.lines.clear();
      endIntervals();
      count(HandshakeRefusal.HANDSHAKE_LIMIT, 10);
      timers.forEach(Runnable::run);
      assertThat(capture.lines).hasSize(1);
    }
  }

  /** Sem temporizador nenhum, a recusa que chega depois do intervalo mostra a contagem. */
  @Test
  void theNextRefusalWritesWhatALostTimerDidNot() {
    count(HandshakeRefusal.TLS_REFUSED, 6);
    timers.clear();
    capture.lines.clear();
    now += Duration.ofSeconds(60).toNanos();

    count(HandshakeRefusal.TLS_REFUSED, 1);

    assertThat(capture.lines).containsExactly(line(HandshakeRefusal.TLS_REFUSED, 6));
  }

  @Test
  void theCountOfTheOpenIntervalIsWrittenOnStop() {
    count(HandshakeRefusal.TLS_REFUSED, 4);
    capture.lines.clear();

    refusals.flush();

    assertThat(capture.lines).containsExactly(line(HandshakeRefusal.TLS_REFUSED, 3));
  }

  @Test
  void theMetricCountsEveryRefusalByEnvironmentAndReason() throws Exception {
    long before = metric("sandbox", "ADDRESS_LIMIT");
    long other = metric("production", "ADDRESS_LIMIT");

    count(HandshakeRefusal.ADDRESS_LIMIT, 7);

    assertThat(metric("sandbox", "ADDRESS_LIMIT")).isEqualTo(before + 7);
    assertThat(metric("production", "ADDRESS_LIMIT")).isEqualTo(other);
    assertThat(
            ManagementFactory.getPlatformMBeanServer()
                .queryNames(new ObjectName("io.github.okeimind.sealing.signer:*"), null))
        .hasSize(12)
        .allSatisfy(name ->
            assertThat(name.getKeyPropertyList()).containsOnlyKeys("type", "environment", "reason"))
        .extracting(name -> name.getKeyProperty("reason"))
        .containsOnly(
            "TLS_REFUSED",
            "HANDSHAKE_TIMEOUT",
            "HANDSHAKE_LIMIT",
            "ADDRESS_LIMIT",
            "CONNECTION_LOST",
            "NOT_ATTENDED");
  }

  private static long metric(String environment, String reason) throws Exception {
    ObjectName name =
        new ObjectName(
            "io.github.okeimind.sealing.signer:type=RefusedHandshakes,environment="
                + environment
                + ",reason="
                + reason);
    return (long) ManagementFactory.getPlatformMBeanServer().getAttribute(name, "Count");
  }

  /** No servidor de verdade: centenas de conexões além do limite de um endereço, uma linha só. */
  @Test
  void refusedConnectionsShareOneLineWithoutTheAddress(@TempDir Path temp) throws Exception {
    SourceAddresses sources = new SourceAddresses();
    try (SignerRig rig = new SignerRig(SealEnvironment.PRODUCTION, temp)) {
      rig.properties.put("okei.signer.max-handshakes-per-address", "1");
      rig.properties.put("okei.signer.handshake-timeout-ms", "20000");
      rig.connector =
          real -> new SealSignerServer.Connector(real.threads(), sources, real.listeners());
      rig.start();
      try (var first = sources.connect("198.51.100.77", rig.port())) {
        for (int i = 0; i < 300; i++) {
          try (var refused = sources.connect("198.51.100.77", rig.port())) {
            assertThat(SignerRig.drain(refused)).isEmpty();
          }
        }
        assertThat(first.isConnected()).isTrue();
        assertThat(refused("ADDRESS_LIMIT")).hasSize(1);
      }
    }
    // A parada mostra o resto da contagem.
    assertThat(refused("ADDRESS_LIMIT")).hasSize(2).last().asString().endsWith("count=299");
    assertThat(capture.lines)
        .noneMatch(line -> line.contains("198.51") || line.contains("127.0.0.1"));
  }

  private Stream<String> refused(String reason) {
    return capture.lines.stream().filter(line -> line.contains("reason=" + reason));
  }
}
