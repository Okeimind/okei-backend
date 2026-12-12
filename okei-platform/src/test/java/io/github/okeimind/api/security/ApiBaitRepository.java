package io.github.okeimind.api.security;

import io.github.okeimind.tenancy.TenantScoped;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/** Repositório só de teste da tabela-isca {@code rls_test.tenant_bait}. */
public class ApiBaitRepository implements TenantScoped {

  private final JdbcTemplate jdbc;

  public ApiBaitRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
  }

  public List<String> labels() {
    return jdbc.queryForList("SELECT label FROM rls_test.tenant_bait ORDER BY label", String.class);
  }

  public List<String> withLabel(String label) {
    return jdbc.queryForList(
        "SELECT label FROM rls_test.tenant_bait WHERE label = ?", String.class, label);
  }

  public void insert(UUID organization, UUID account, String environment, String label) {
    jdbc.update(
        "INSERT INTO rls_test.tenant_bait (id, organization_id, account_id, environment, label)"
            + " VALUES (?, ?, ?, ?, ?)",
        UUID.randomUUID(),
        organization,
        account,
        environment,
        label);
  }
}
