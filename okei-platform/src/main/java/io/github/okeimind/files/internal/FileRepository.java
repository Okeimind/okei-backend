package io.github.okeimind.files.internal;

import io.github.okeimind.files.FileStatus;
import io.github.okeimind.shared.DatabaseTime;
import io.github.okeimind.shared.TableAccessException;
import io.github.okeimind.tenancy.TenantScoped;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Gravação de {@code file} no contexto de tenant aberto pelo {@code TenantContext}. O arquivo nasce
 * em {@code awaiting_upload} e sai dele uma vez, para {@code valid} ou {@code rejected}; depois
 * disso o banco recusa mudar o conteúdo. Toda falha do JDBC sai como {@link TableAccessException},
 * só com a tabela, a operação e o SQLSTATE.
 */
public class FileRepository implements TenantScoped {

  private static final String TABLE = "file";

  private final JdbcTemplate jdbc;

  public FileRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
  }

  /** Arquivo novo, em {@code awaiting_upload}. */
  public record NewFile(
      UUID id,
      UUID organizationId,
      UUID accountId,
      String environment,
      UUID storageLocationId,
      String storageKey,
      long declaredSizeBytes,
      Instant createdAt,
      Instant expiresAt) {
    public NewFile {
      Objects.requireNonNull(id, "id");
      Objects.requireNonNull(storageKey, "storageKey");
    }
  }

  public void insert(NewFile file) {
    guarded(
        "insert",
        () ->
            jdbc.update(
                "INSERT INTO public.file (id, organization_id, account_id, environment,"
                    + " storage_location_id, storage_key, declared_size_bytes, status, created_at,"
                    + " expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                file.id(),
                file.organizationId(),
                file.accountId(),
                file.environment(),
                file.storageLocationId(),
                file.storageKey(),
                file.declaredSizeBytes(),
                FileStatus.AWAITING_UPLOAD.value(),
                DatabaseTime.toColumn(file.createdAt()),
                DatabaseTime.toColumn(file.expiresAt())));
  }

  /** Marca o arquivo como válido, com o tamanho real, o hash e as páginas. */
  public boolean markValid(UUID id, long sizeBytes, byte[] sha256, int pages) {
    return guarded(
            "update",
            () ->
                jdbc.update(
                    "UPDATE public.file SET status = ?, size_bytes = ?, sha256 = ?, pages = ?"
                        + " WHERE id = ? AND status = ?",
                    FileStatus.VALID.value(),
                    sizeBytes,
                    sha256,
                    pages,
                    id,
                    FileStatus.AWAITING_UPLOAD.value()))
        == 1;
  }

  /** Marca o arquivo como recusado, com o código do motivo. */
  public boolean markRejected(UUID id, String rejectionCode) {
    return guarded(
            "update",
            () ->
                jdbc.update(
                    "UPDATE public.file SET status = ?, rejection_code = ?"
                        + " WHERE id = ? AND status = ?",
                    FileStatus.REJECTED.value(),
                    rejectionCode,
                    id,
                    FileStatus.AWAITING_UPLOAD.value()))
        == 1;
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
