package io.github.okeimind.iam.internal;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * {@link OperatorRepository} sobre o {@code DataSource} da aplicação. Sem tenant: fica na lista de
 * exceções da regra 3 do {@code ArchitectureTest}.
 */
public class JdbcOperatorRepository implements OperatorRepository {

  /** Chave da trava consultiva do cadastro de operadores, fixa na ferramenta. */
  static final long REGISTRY_LOCK = 0x6f70657261746f72L;

  private final JdbcTemplate jdbc;

  public JdbcOperatorRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
  }

  @Override
  public Optional<String> lockStatus(UUID id) {
    return first(
        jdbc.queryForList(
            "SELECT status FROM public.operator WHERE id = ? FOR SHARE", String.class, id));
  }

  @Override
  public Optional<String> lockStatusForUpdate(UUID id) {
    return first(
        jdbc.queryForList(
            "SELECT status FROM public.operator WHERE id = ? FOR UPDATE", String.class, id));
  }

  @Override
  public boolean tryLockRegistry() {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT pg_catalog.pg_try_advisory_xact_lock(?)", Boolean.class, REGISTRY_LOCK));
  }

  @Override
  public boolean isEmpty() {
    return Boolean.TRUE.equals(
        jdbc.queryForObject("SELECT NOT EXISTS (SELECT 1 FROM public.operator)", Boolean.class));
  }

  @Override
  public long countActive() {
    Long count =
        jdbc.queryForObject(
            "SELECT count(*) FROM public.operator WHERE status = 'active'", Long.class);
    return count == null ? 0 : count;
  }

  @Override
  public void insert(UUID id, String displayName, Instant createdAt, @Nullable UUID createdBy) {
    jdbc.update(
        "INSERT INTO public.operator (id, display_name, created_at, created_by)"
            + " VALUES (?, ?, ?, ?)",
        id,
        displayName,
        Timestamp.from(createdAt),
        createdBy);
  }

  @Override
  public int deactivate(UUID id, Instant changedAt, UUID changedBy) {
    return jdbc.update(
        "UPDATE public.operator SET status = 'inactive', status_changed_at = ?,"
            + " status_changed_by = ? WHERE id = ? AND status = 'active'",
        Timestamp.from(changedAt),
        changedBy,
        id);
  }

  private static Optional<String> first(List<String> rows) {
    return rows.stream().findFirst();
  }
}
