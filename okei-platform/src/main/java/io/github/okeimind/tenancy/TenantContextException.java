package io.github.okeimind.tenancy;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Recusa do contexto de tenant. A mensagem é fixa por motivo e não traz organização, conta, valor
 * de escopo nem texto de SQL.
 */
public class TenantContextException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /** Motivo da recusa. */
  public enum Reason {
    /** A execução não declarou escopo de tenant. */
    NO_SCOPE("no tenant scope is declared for this call"),
    /** Não há transação ativa: o contexto não é aberto em autocommit. */
    NO_TRANSACTION("the tenant context needs an active transaction"),
    /** A transação física corrente não abriu contexto de tenant. */
    NOT_OPENED("the current transaction did not open a tenant context"),
    /** A transação física corrente já tem contexto de outro escopo. */
    SCOPE_CHANGED("the current transaction already has a different tenant context"),
    /** Escopo incompleto ou inválido, recusado pela aplicação ou pelo banco. */
    INVALID_SCOPE("the tenant scope is incomplete or invalid"),
    /**
     * A troca de escopo na mesma transação aceita só outro escopo {@code org} da organização já
     * aberta.
     */
    SWITCH_REFUSED(
        "the scope switch accepts only another organization-wide scope of the same tenant"),
    /** O banco não abriu o contexto por outro motivo. */
    OPEN_FAILED("the tenant context could not be opened");

    private final String message;

    Reason(String message) {
      this.message = message;
    }
  }

  private final Reason reason;

  public TenantContextException(Reason reason) {
    this(reason, null);
  }

  /**
   * A causa só é anexada quando não carrega dado de tenant, como numa falha de conexão. A recusa da
   * combinação pelo banco vira {@link Reason#INVALID_SCOPE} sem causa.
   */
  public TenantContextException(Reason reason, @Nullable Throwable cause) {
    super(Objects.requireNonNull(reason, "reason").message, cause);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
