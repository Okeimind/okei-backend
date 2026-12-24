package io.github.okeimind.tenancy.internal;

import io.github.okeimind.tenancy.Organizations;
import io.github.okeimind.tenancy.TenantScoped;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * {@link Organizations} sobre a tabela {@code organization}, no contexto de tenant da transação. A
 * leitura do estado trava a linha ({@code FOR NO KEY UPDATE}) até o fim da transação: duas mudanças
 * de estado da mesma organização, ou a emissão de credencial e a desativação, não leem o mesmo
 * estado ao mesmo tempo; a segunda espera a primeira e relê o estado confirmado.
 *
 * <p>A trava não é {@code FOR UPDATE} de propósito. Quem grava evento na cadeia da organização
 * trava a cabeça e depois pede {@code FOR KEY SHARE} na organização, pela chave estrangeira do
 * evento; a ferramenta trava a organização e depois a cabeça. O {@code FOR UPDATE} conflita com o
 * {@code FOR KEY SHARE} e fecharia um ciclo entre os dois; o {@code FOR NO KEY UPDATE} não
 * conflita, e a gravação com chave estrangeira para a organização não espera a ferramenta.
 *
 * <p>Grava só as colunas que o grant do papel da ferramenta permite: {@code id}, {@code name} e
 * {@code created_at} na criação e {@code status} na mudança.
 */
public class JdbcOrganizations implements Organizations, TenantScoped {

  private final JdbcTemplate jdbc;

  public JdbcOrganizations(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
  }

  @Override
  public void create(UUID id, String name, Instant createdAt) {
    jdbc.update(
        "INSERT INTO public.organization (id, name, created_at) VALUES (?, ?, ?)",
        id,
        name,
        Timestamp.from(createdAt));
  }

  @Override
  public Optional<Status> status(UUID id) {
    return jdbc
        .queryForList(
            "SELECT status FROM public.organization WHERE id = ? FOR NO KEY UPDATE",
            String.class,
            id)
        .stream()
        .findFirst()
        .flatMap(Organizations::statusOf);
  }

  @Override
  public int changeStatus(UUID id, Status status) {
    return jdbc.update(
        "UPDATE public.organization SET status = ? WHERE id = ?", status.value(), id);
  }
}
