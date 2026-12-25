package io.github.okeimind.iam.internal;

import io.github.okeimind.tenancy.TenantScoped;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Avança {@code last_used_at} no escopo corrente. A linha presa por outra transação faz o comando
 * falhar na hora ({@code NOWAIT}), e o teto de tempo cobre a espera por uma trava da tabela, como a
 * de uma migração.
 */
public class LastUsedRepository implements TenantScoped {

  private static final int TIMEOUT_SECONDS = 1;

  private final JdbcTemplate jdbc;

  public LastUsedRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
    this.jdbc.setQueryTimeout(TIMEOUT_SECONDS);
  }

  /**
   * Grava o maior entre o instante e o que já está na linha.
   *
   * @return linhas alcançadas: 0 se o escopo corrente não enxerga a credencial
   */
  public int advance(UUID credentialId, Instant lastUsed) {
    return jdbc.update(
        """
        UPDATE ONLY public.api_credential
           SET last_used_at = greatest(last_used_at, ?)
         WHERE id = (
               SELECT id FROM ONLY public.api_credential WHERE id = ? FOR NO KEY UPDATE NOWAIT)
        """,
        Timestamp.from(lastUsed),
        credentialId);
  }
}
