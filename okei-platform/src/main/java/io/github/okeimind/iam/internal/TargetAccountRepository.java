package io.github.okeimind.iam.internal;

import io.github.okeimind.tenancy.TenantScoped;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Lê a conta-alvo da credencial de organização, no escopo {@code org} da credencial. A política de
 * {@code account} só mostra contas da mesma organização e do mesmo ambiente do contexto: conta de
 * outra organização, de outro ambiente ou inexistente volta vazia, sem distinção.
 */
public class TargetAccountRepository implements TenantScoped {

  private final JdbcTemplate jdbc;

  public TargetAccountRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
  }

  /** Estado da conta ({@code active} ou {@code deactivated}), se o escopo corrente a enxerga. */
  public Optional<String> statusOf(UUID accountId) {
    List<String> rows =
        jdbc.queryForList(
            "SELECT status FROM public.account WHERE id = ?", String.class, accountId);
    return rows.stream().findFirst();
  }
}
