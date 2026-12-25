package io.github.okeimind.shared;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;

/** Uma linha da {@code control_run} em memória, lida pelo {@link ControlRuns} de verdade. */
public final class FakeControlRuns {

  private static final Instant FIRST = Instant.parse("2026-12-24T03:00:00Z");

  private volatile long count;
  private volatile Duration elapsed = Duration.ZERO;
  private volatile boolean down;
  private volatile Runnable beforeRead = () -> {};
  private final AtomicInteger reads = new AtomicInteger();

  /** Sem linha. */
  public static FakeControlRuns empty() {
    return new FakeControlRuns();
  }

  static FakeControlRuns concluded(long count, Duration elapsed) {
    FakeControlRuns runs = new FakeControlRuns();
    runs.count = count;
    runs.elapsed = elapsed;
    return runs;
  }

  /** Mais uma conclusão, agora. */
  synchronized void conclude() {
    elapsed = Duration.ZERO;
    count++;
  }

  void down(boolean value) {
    down = value;
  }

  /** Quantas vezes a linha foi lida, com ou sem resposta. */
  int reads() {
    return reads.get();
  }

  void beforeEachRead(Runnable step) {
    beforeRead = step;
  }

  long count() {
    return count;
  }

  /** O instante da conclusão de número {@code count}. */
  static Instant at(long count) {
    return FIRST.plus(Duration.ofDays(count));
  }

  public ControlRuns runs() {
    DataSource dataSource = mock(DataSource.class);
    try {
      when(dataSource.getConnection()).thenAnswer(call -> connection());
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
    return new ControlRuns(dataSource, Clock.systemUTC());
  }

  private Connection connection() throws SQLException {
    reads.incrementAndGet();
    beforeRead.run();
    if (down) {
      throw new SQLException("down", "08001");
    }
    long now = count;
    ResultSet result = mock(ResultSet.class);
    when(result.next()).thenReturn(now > 0, false);
    when(result.getTimestamp(1)).thenReturn(Timestamp.from(at(now)));
    when(result.getLong(2)).thenReturn(elapsed.toNanos() / 1000);
    when(result.getLong(3)).thenReturn(now);
    PreparedStatement statement = mock(PreparedStatement.class);
    when(statement.executeQuery()).thenReturn(result);
    Connection connection = mock(Connection.class);
    when(connection.prepareStatement(anyString())).thenReturn(statement);
    return connection;
  }
}
