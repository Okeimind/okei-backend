package io.github.okeimind.db;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.testcontainers.containers.output.OutputFrame.OutputType;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Duração de cada instrução de um papel, contada pelo servidor: o mesmo relógio que o {@code
 * statement_timeout} usa, sem o tempo de rede nem o do driver. Vale para as sessões abertas depois
 * de {@link #record}.
 */
public final class StatementDurations {

  /** A instrução mais demorada: o começo do texto dela e o tempo. */
  public record Longest(double millis, String statement) {}

  private static final Pattern LINE =
      Pattern.compile(
          "(?m)^role=(\\w+) LOG:\\s+duration: ([0-9.]+) ms\\s+"
              + "(?:statement|execute [^:]*): (.{0,80})");

  private StatementDurations() {}

  /** Passa a registrar as instruções dos papéis. A conexão é a do superusuário do contêiner. */
  public static void record(Connection admin, String... roles) throws SQLException {
    try (Statement statement = admin.createStatement()) {
      statement.execute("ALTER SYSTEM SET log_line_prefix = 'role=%u '");
      statement.execute("SELECT pg_reload_conf()");
      for (String role : roles) {
        statement.execute("ALTER ROLE " + role + " SET log_min_duration_statement = 0");
      }
    }
  }

  /** A maior instrução de cada papel até agora. */
  public static Map<String, Longest> longest(PostgreSQLContainer container) {
    Map<String, Longest> longest = new TreeMap<>();
    Matcher line = LINE.matcher(container.getLogs(OutputType.STDERR));
    while (line.find()) {
      Longest current = new Longest(Double.parseDouble(line.group(2)), line.group(3));
      longest.merge(line.group(1), current, (a, b) -> a.millis() >= b.millis() ? a : b);
    }
    return longest;
  }
}
