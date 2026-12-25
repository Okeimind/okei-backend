package io.github.okeimind.ops;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.okeimind.ops.internal.jobs.SchedulerLocks;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.ClockProvider;
import net.javacrumbs.shedlock.core.LockConfiguration;
import org.slf4j.LoggerFactory;

/**
 * O corte da trava das tarefas agendadas para a varredura de log, sem Docker: uma vez com o banco
 * dizendo que cortou e outra com ele fora do ar, com um canário na mensagem.
 */
final class SchedulerLockLogScan {

  final List<String> lines = new ArrayList<>();
  final List<String> controlLines = new ArrayList<>();
  final String canary = "canary-" + HexFormat.of().formatHex(random());

  /** A hora do relógio da aplicação, que entra na configuração da trava. */
  final String instant = "03:14:15.926";

  static SchedulerLockLogScan run() {
    SchedulerLockLogScan scan = new SchedulerLockLogScan();
    try (CapturedLogs captured = CapturedLogs.start()) {
      scan.exercise();
      scan.lines.addAll(captured.lines());
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    } finally {
      ClockProvider.setClock(Clock.systemUTC());
    }
    // Controle: o canário escrito de propósito aparece na captura
    try (CapturedLogs captured = CapturedLogs.start()) {
      LoggerFactory.getLogger("io.github.okeimind.ops.caller").warn("control " + scan.canary);
      scan.controlLines.addAll(captured.lines());
    }
    return scan;
  }

  private void exercise() throws SQLException {
    Connection connection = mock(Connection.class, RETURNS_DEEP_STUBS);
    when(connection.prepareStatement(anyString()).executeUpdate()).thenReturn(1);
    DataSource up = mock(DataSource.class);
    when(up.getConnection()).thenReturn(connection);
    lock(up);

    DataSource down = mock(DataSource.class);
    when(down.getConnection()).thenThrow(new SQLException("refused for " + canary, "08001"));
    lock(down);
  }

  private void lock(DataSource dataSource) {
    Instant now = Instant.parse("2026-12-24T" + instant + "Z");
    try {
      SchedulerLocks.jdbc(
              dataSource,
              Clock.fixed(now, java.time.ZoneOffset.UTC),
              new SimpleMeterRegistry(),
              (task, delay) -> {})
          .lock(new LockConfiguration(now, "audit-anchor", Duration.ofMinutes(37), Duration.ZERO));
    } catch (RuntimeException e) {
      // Sem o banco, a própria trava falha depois do corte, e quem agenda a tarefa trata disso
      lines.add(e.getClass().getName());
    }
  }

  private static byte[] random() {
    byte[] bytes = new byte[8];
    new SecureRandom().nextBytes(bytes);
    return bytes;
  }
}
