package io.github.okeimind.idempotency;

import io.github.okeimind.shared.DatabaseTime;
import io.github.okeimind.tenancy.TenantScoped;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/** Repositório só de teste das tabelas {@code idem_test.widget} e {@code idem_test.commit_bomb}. */
public class WidgetRepository implements TenantScoped {

  /** Widget lido do banco. */
  public record Widget(UUID id, String label, boolean canceled) {}

  private final JdbcTemplate jdbc;

  public WidgetRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
  }

  public void insert(
      UUID id, UUID organization, UUID account, String environment, String label, Instant at) {
    jdbc.update(
        "INSERT INTO idem_test.widget (id, organization_id, account_id, environment, label,"
            + " canceled, created_at) VALUES (?, ?, ?, ?, ?, false, ?)",
        id,
        organization,
        account,
        environment,
        label,
        DatabaseTime.toColumn(at));
  }

  public Optional<Widget> find(UUID id) {
    List<Widget> found =
        jdbc.query(
            "SELECT id, label, canceled FROM idem_test.widget WHERE id = ?",
            (row, number) ->
                new Widget(
                    row.getObject("id", UUID.class),
                    row.getString("label"),
                    row.getBoolean("canceled")),
            id);
    return found.stream().findFirst();
  }

  public boolean cancel(UUID id) {
    return jdbc.update("UPDATE idem_test.widget SET canceled = true WHERE id = ?", id) == 1;
  }

  /** Grava uma linha que só falha no commit, pela chave estrangeira adiada. */
  public void armCommitBomb(UUID organization, UUID account, String environment) {
    jdbc.update(
        "INSERT INTO idem_test.commit_bomb (id, organization_id, account_id, environment,"
            + " widget_id) VALUES (?, ?, ?, ?, ?)",
        UUID.randomUUID(),
        organization,
        account,
        environment,
        UUID.randomUUID());
  }
}
