package io.github.okeimind.audit.verify;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Verificação que não pôde rodar. A mensagem é fixa e traz no máximo o SQLSTATE, sem a causa: o
 * texto do PostgreSQL pode trazer dados da linha.
 */
public final class AuditVerificationException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /** Motivo da falha. */
  public enum Failure {
    /** A conexão dada não está numa transação somente leitura. */
    CONNECTION_NOT_READ_ONLY,
    /**
     * A transação não tem um instantâneo só: autocommit ligado, ou isolamento fora de {@code
     * REPEATABLE READ} e {@code SERIALIZABLE}.
     */
    CONNECTION_WITHOUT_SNAPSHOT,
    /** O banco recusou ou interrompeu uma leitura. */
    READ_FAILED,
    /** Ambiente fora de {@code production} e {@code sandbox}. */
    UNKNOWN_ENVIRONMENT
  }

  private final Failure failure;
  private final @Nullable String sqlState;

  public AuditVerificationException(Failure failure, @Nullable String sqlState) {
    super(
        "audit verification failed: "
            + failure
            + (sqlState == null ? "" : " sqlstate=" + sqlState));
    this.failure = Objects.requireNonNull(failure, "failure");
    this.sqlState = sqlState;
  }

  public Failure failure() {
    return failure;
  }

  public @Nullable String sqlState() {
    return sqlState;
  }
}
