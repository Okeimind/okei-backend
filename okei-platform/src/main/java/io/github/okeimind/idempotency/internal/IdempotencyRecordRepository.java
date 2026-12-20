package io.github.okeimind.idempotency.internal;

import io.github.okeimind.shared.DatabaseTime;
import io.github.okeimind.shared.TableAccessException;
import io.github.okeimind.tenancy.TenantScoped;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Leitura e gravação de {@code idempotency_record} e a trava consultiva de transação, no contexto
 * de tenant aberto pelo {@code TenantContext}. Toda falha do JDBC sai como {@link
 * TableAccessException}, só com a tabela, a operação e o SQLSTATE.
 */
public class IdempotencyRecordRepository implements TenantScoped {

  private static final String TABLE = "idempotency_record";

  /** SQLSTATE da violação de unicidade. */
  public static final String UNIQUE_VIOLATION = "23505";

  private final JdbcTemplate jdbc;

  public IdempotencyRecordRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
  }

  /** Registro lido do banco. */
  public record StoredRecord(
      UUID id,
      byte[] requestSha256,
      String resourceType,
      UUID resourceId,
      int statusHttp,
      Instant expiresAt) {

    @Override
    public String toString() {
      return "StoredRecord[redacted]";
    }
  }

  /** Registro novo, com as colunas de tenant do escopo da requisição. */
  public record NewRecord(
      UUID id,
      UUID organizationId,
      @Nullable UUID accountId,
      RecordKey key,
      byte[] requestSha256,
      String resourceType,
      UUID resourceId,
      int statusHttp,
      Instant createdAt,
      Instant expiresAt) {

    public NewRecord {
      Objects.requireNonNull(id, "id");
      Objects.requireNonNull(key, "key");
    }

    @Override
    public String toString() {
      return "NewRecord[redacted]";
    }
  }

  /**
   * Tenta a trava consultiva de transação, sem esperar. A trava sai sozinha no commit ou no
   * rollback; não existe liberação manual.
   */
  public boolean tryLock(long lockKey) {
    Boolean acquired =
        guarded(
            "lock",
            () ->
                jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class, lockKey));
    return Boolean.TRUE.equals(acquired);
  }

  /** Registro visível no contexto com o mesmo ambiente, dono, método, rota e chave. */
  public Optional<StoredRecord> find(RecordKey key) {
    List<StoredRecord> found =
        guarded(
            "select",
            () ->
                jdbc.query(
                    "SELECT id, request_sha256, resource_type, resource_id, status_http, expires_at"
                        + " FROM public.idempotency_record"
                        + " WHERE environment = ? AND owner_type = ? AND owner_id = ?"
                        + " AND method = ? AND route = ? AND idempotency_key_sha256 = ?",
                    (row, number) ->
                        new StoredRecord(
                            row.getObject("id", UUID.class),
                            row.getBytes("request_sha256"),
                            row.getString("resource_type"),
                            row.getObject("resource_id", UUID.class),
                            row.getInt("status_http"),
                            row.getObject("expires_at", OffsetDateTime.class).toInstant()),
                    key.environment(),
                    key.owner().type(),
                    key.owner().id(),
                    key.method(),
                    key.route(),
                    keyHash(key)));
    if (found.size() > 1) {
      // O índice único permite uma linha só por ambiente, dono, método, rota e chave.
      throw new IllegalStateException("more than one idempotency record for one key");
    }
    return found.stream().findFirst();
  }

  public void insert(NewRecord record) {
    RecordKey key = record.key();
    guarded(
        "insert",
        () ->
            jdbc.update(
                "INSERT INTO public.idempotency_record (id, organization_id, account_id,"
                    + " environment, owner_type, owner_id, method, route, idempotency_key_sha256,"
                    + " request_sha256, resource_type, resource_id, status_http, created_at,"
                    + " expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                record.id(),
                record.organizationId(),
                record.accountId(),
                key.environment(),
                key.owner().type(),
                key.owner().id(),
                key.method(),
                key.route(),
                keyHash(key),
                record.requestSha256(),
                record.resourceType(),
                record.resourceId(),
                record.statusHttp(),
                DatabaseTime.toColumn(record.createdAt()),
                DatabaseTime.toColumn(record.expiresAt())));
  }

  /** Apaga o registro vencido que vai ser substituído. */
  public void delete(UUID id) {
    guarded("delete", () -> jdbc.update("DELETE FROM public.idempotency_record WHERE id = ?", id));
  }

  /** SHA-256 da chave recebida. A chave em claro não vai ao banco. */
  static byte[] keyHash(RecordKey key) {
    return Digests.sha256()
        .digest(key.key().value().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
  }

  private static <T> T guarded(String operation, Supplier<T> action) {
    try {
      return action.get();
    } catch (DataAccessException e) {
      String state = "unknown";
      for (Throwable cause = e; cause != null; cause = cause.getCause()) {
        if (cause instanceof SQLException sql && sql.getSQLState() != null) {
          state = sql.getSQLState();
          break;
        }
      }
      throw new TableAccessException(TABLE, operation, state);
    }
  }
}
