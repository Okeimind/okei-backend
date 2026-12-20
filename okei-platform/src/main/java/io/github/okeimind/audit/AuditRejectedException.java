package io.github.okeimind.audit;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Recusa de uma escrita na trilha, com o motivo. A mensagem é fixa por motivo. Quando a recusa vem
 * do banco, a exceção guarda só o SQLSTATE, sem a causa: o texto do PostgreSQL pode trazer a linha
 * recusada, com o payload.
 */
public final class AuditRejectedException extends AuditException {

  private static final long serialVersionUID = 1L;

  /** Motivo da recusa. */
  public enum Reason {
    /** A execução não declarou ator. */
    NO_ACTOR("no actor is declared for this call"),
    /** A execução já tem outro ator declarado. */
    ACTOR_CHANGED("the call already has a different actor"),
    /** O ator plataforma só grava os tipos de evento automáticos. */
    PLATFORM_NOT_AUTOMATIC("the platform actor only records automatic event types"),
    /** Tipo de evento fora do formato ou dados que a JCS não aceita. */
    INVALID_EVENT("the audit event is invalid"),
    /** O escopo não combina com o contexto de tenant da transação. */
    SCOPE_MISMATCH("the audit scope does not match the tenant context"),
    /** A cabeça do escopo não existe ou não é visível no contexto de tenant. */
    CHAIN_NOT_FOUND("the audit chain does not exist in the tenant context"),
    /** A cabeça do escopo já existe. */
    CHAIN_EXISTS("the audit chain already exists"),
    /** O banco recusou a escrita: gatilho da cadeia, restrição, permissão ou trava. */
    WRITE_FAILED("the database refused the audit write");

    private final String message;

    Reason(String message) {
      this.message = message;
    }
  }

  private final Reason reason;
  private final @Nullable String sqlState;

  public AuditRejectedException(Reason reason) {
    this(reason, null);
  }

  public AuditRejectedException(Reason reason, @Nullable String sqlState) {
    super(Objects.requireNonNull(reason, "reason").message);
    this.reason = reason;
    this.sqlState = sqlState;
  }

  public Reason reason() {
    return reason;
  }

  /** SQLSTATE da recusa do banco, ou nulo quando a recusa não veio dele. */
  public @Nullable String sqlState() {
    return sqlState;
  }
}
