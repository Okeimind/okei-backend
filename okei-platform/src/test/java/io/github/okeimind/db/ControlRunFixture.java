package io.github.okeimind.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Optional;

/**
 * Estado gravado da {@code control_run} nos testes. O gatilho recusa instante de fora também do
 * dono, e por isso a conclusão no passado entra como dono da tabela com o gatilho desligado, numa
 * transação só. Fora do banco de teste ninguém faz isso.
 */
public final class ControlRunFixture {

  /** Uma linha: o instante do banco, os segundos decorridos calculados nele e a contagem. */
  public record Row(Instant concludedAt, double secondsAgo, long conclusions) {}

  private final MigratedPostgres database;

  public ControlRunFixture(MigratedPostgres database) {
    this.database = database;
  }

  /** Tira todas as linhas. */
  public void clear() throws SQLException {
    asOwnerWithoutTheTrigger("control_run_no_removal", "DELETE FROM public.control_run");
  }

  /** O controle concluiu há {@code ago}, um intervalo do PostgreSQL como {@code 20 hours}. */
  public void concludedAgo(String control, String environment, String ago) throws SQLException {
    asOwnerWithoutTheTrigger(
        "control_run_database_time",
        "INSERT INTO public.control_run (control, environment, concluded_at, conclusions) VALUES ('"
            + control
            + "', '"
            + environment
            + "', statement_timestamp() - interval '"
            + ago
            + "', 1) ON CONFLICT (control, environment)"
            + " DO UPDATE SET concluded_at = EXCLUDED.concluded_at");
  }

  /** A linha do controle, lida pelo administrador. */
  public Optional<Row> row(String control, String environment) throws SQLException {
    try (Connection admin = database.admin();
        PreparedStatement statement =
            admin.prepareStatement(
                "SELECT concluded_at, EXTRACT(EPOCH FROM statement_timestamp() - concluded_at),"
                    + " conclusions FROM public.control_run"
                    + " WHERE control = ? AND environment = ?")) {
      statement.setString(1, control);
      statement.setString(2, environment);
      try (ResultSet result = statement.executeQuery()) {
        return result.next()
            ? Optional.of(
                new Row(result.getTimestamp(1).toInstant(), result.getDouble(2), result.getLong(3)))
            : Optional.empty();
      }
    }
  }

  private void asOwnerWithoutTheTrigger(String trigger, String sql) throws SQLException {
    try (Connection admin = database.admin();
        Statement statement = admin.createStatement()) {
      admin.setAutoCommit(false);
      statement.execute("SET LOCAL ROLE app_migrator");
      statement.execute("ALTER TABLE public.control_run DISABLE TRIGGER " + trigger);
      statement.execute(sql);
      statement.execute("ALTER TABLE public.control_run ENABLE TRIGGER " + trigger);
      admin.commit();
    }
  }
}
