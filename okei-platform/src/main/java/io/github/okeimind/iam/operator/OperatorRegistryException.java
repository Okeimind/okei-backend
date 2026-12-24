package io.github.okeimind.iam.operator;

import java.util.Objects;

/** Recusa do cadastro de operadores, com o motivo. A mensagem é fixa por motivo, sem dado. */
public final class OperatorRegistryException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /** Motivo da recusa. */
  public enum Reason {
    /** {@code --bootstrap} com algum operador já cadastrado, ativo ou inativo. */
    BOOTSTRAP_REFUSED("bootstrap_refused", "the first operator already exists"),
    /** Outra execução do cadastro está em curso; a trava do cadastro não espera. */
    REGISTRY_BUSY("registry_busy", "another operator registry change is running"),
    /** O operador a inativar não existe. */
    TARGET_NOT_FOUND("target_not_found", "the target operator does not exist"),
    /** O operador a inativar já está inativo. */
    TARGET_NOT_ACTIVE("target_not_active", "the target operator is not active"),
    /** A inativação deixaria o cadastro sem operador ativo. */
    LAST_ACTIVE_OPERATOR("last_active_operator", "the last active operator stays active"),
    /** Nome de exibição fora da regra de {@code DisplayNames}. */
    INVALID_NAME(
        "invalid_name",
        "the display name must have 1 to 200 characters, a visible one and no control character");

    private final String code;
    private final String message;

    Reason(String code, String message) {
      this.code = code;
      this.message = message;
    }

    /** Código curto do motivo, para a saída da ferramenta. */
    public String code() {
      return code;
    }
  }

  private final Reason reason;

  public OperatorRegistryException(Reason reason) {
    super(Objects.requireNonNull(reason, "reason").message, null, false, false);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
