package io.github.okeimind.privacy;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;

/**
 * Keystore falso, sem banco, para a varredura de log dos caminhos de falha do ciclo de WAL. A linha
 * {@code wal_cycle} tem um pedido pendente desde o instante dado. No modo {@link Mode#SERVER_ERROR}
 * a terceira troca de segmento sai com erro do servidor cuja mensagem traz o canário e um nome de
 * segmento; no modo {@link Mode#RETAINED} as trocas andam, mas o {@code pg_ls_waldir()} lista para
 * sempre o segmento do começo do ciclo, como um slot que o segura. Os nomes de segmento que o falso
 * devolve ficam em {@link #segmentNames}, para a varredura conferir que nenhum sai no log.
 */
final class FakeWalCycleKeystore {

  enum Mode {
    SERVER_ERROR,
    RETAINED
  }

  final Set<String> segmentNames = new LinkedHashSet<>();

  private final String canary;
  private final Mode mode;
  private final Instant pendingSince;
  private final Duration pendingAge;
  private final AtomicLong segment = new AtomicLong(0x10);
  private final AtomicLong switches = new AtomicLong();
  private String first;

  FakeWalCycleKeystore(String canary, Mode mode, Instant now, Duration pendingAge) {
    this.canary = canary;
    this.mode = mode;
    this.pendingSince = now.minus(pendingAge);
    this.pendingAge = pendingAge;
  }

  DataSource dataSource() {
    return proxy(
        DataSource.class,
        (proxy, method, args) ->
            switch (method.getName()) {
              case "getConnection" -> connection();
              case "toString" -> "FakeWalCycleKeystore";
              default -> throw new UnsupportedOperationException(method.getName());
            });
  }

  private Connection connection() {
    return proxy(
        Connection.class,
        (proxy, method, args) ->
            switch (method.getName()) {
              case "prepareStatement" -> prepared((String) args[0]);
              case "createStatement" -> statement();
              case "setAutoCommit", "close", "commit", "rollback" -> null;
              case "toString" -> "connection";
              default -> throw new UnsupportedOperationException(method.getName());
            });
  }

  private PreparedStatement prepared(String sql) {
    return proxy(
        PreparedStatement.class,
        (proxy, method, args) ->
            switch (method.getName()) {
              case "executeQuery" -> {
                if (sql.contains("SELECT pending_since")) {
                  long pendingFor = pendingAge.toNanos() / 1_000;
                  yield resultSet(
                      List.<Object[]>of(
                          new Object[] {Timestamp.from(pendingSince), pendingFor, null, 0L}));
                }
                yield resultSet(List.of());
              }
              case "executeUpdate" -> 1;
              case "close" -> null;
              default -> {
                if (method.getName().startsWith("set")) {
                  yield null;
                }
                throw new UnsupportedOperationException(method.getName());
              }
            });
  }

  private Statement statement() {
    return proxy(
        Statement.class,
        (proxy, method, args) ->
            switch (method.getName()) {
              case "executeQuery" -> query((String) args[0]);
              case "execute" -> false;
              case "close" -> null;
              default -> throw new UnsupportedOperationException(method.getName());
            });
  }

  private ResultSet query(String sql) throws SQLException {
    List<Object[]> rows = new ArrayList<>();
    if (sql.contains("_settings")) {
      rows.add(new Object[] {"max_wal_size", "64", "MB"});
      rows.add(new Object[] {"wal_keep_size", "0", "MB"});
      rows.add(new Object[] {"wal_segment_size", "16777216", "B"});
    } else if (sql.contains("pg_walfile_name")) {
      String name = name(segment.get());
      if (first == null) {
        first = name;
      }
      rows.add(new Object[] {name});
    } else if (sql.contains("pg_switch_wal")) {
      if (mode == Mode.SERVER_ERROR && switches.incrementAndGet() == 3) {
        throw new SQLException(
            "could not write to file \"pg_wal/" + name(segment.get()) + "\": " + canary, "58030");
      }
      segment.incrementAndGet();
      rows.add(new Object[] {"0/0"});
    } else if (sql.contains("pg_ls_waldir")) {
      rows.add(new Object[] {first});
      rows.add(new Object[] {name(segment.get())});
      rows.add(new Object[] {name(segment.get() + 4)});
    }
    return resultSet(rows);
  }

  private String name(long number) {
    String name = String.format("00000001%08X%08X", number >>> 8, number & 0xFF);
    segmentNames.add(name);
    return name;
  }

  private static ResultSet resultSet(List<Object[]> rows) {
    int[] cursor = {-1};
    return proxy(
        ResultSet.class,
        (proxy, method, args) -> {
          String name = method.getName();
          if (name.equals("next")) {
            return ++cursor[0] < rows.size();
          }
          if (name.equals("close")) {
            return null;
          }
          Object value = rows.get(cursor[0])[(Integer) args[0] - 1];
          return switch (name) {
            case "getString" -> value == null ? null : value.toString();
            case "getTimestamp" -> (Timestamp) value;
            case "getLong" -> (Long) value;
            default -> throw new UnsupportedOperationException(name);
          };
        });
  }

  @SuppressWarnings("unchecked")
  private static <T> T proxy(Class<T> type, InvocationHandler handler) {
    return (T)
        Proxy.newProxyInstance(
            FakeWalCycleKeystore.class.getClassLoader(), new Class<?>[] {type}, handler);
  }
}
