package io.github.okeimind.shared;

import java.util.Objects;

/**
 * A TSA devolveu um carimbo que não passou na conferência. O carimbo nunca é entregue, a falha não
 * é repetível e a porta registra um alerta.
 */
public final class InvalidTimestampException extends TimestampException {

  private static final long serialVersionUID = 1L;

  /** Motivos de recusa do carimbo. O conjunto é fechado: é também o rótulo da métrica. */
  public enum Reason {
    /** A assinatura do token, ou a estrutura assinada dele, não confere. */
    INVALID_SIGNATURE("invalid_signature"),
    /** O certificado da TSA não encadeia a uma âncora de confiança do ambiente. */
    UNTRUSTED_TSA("untrusted_tsa"),
    /**
     * O certificado da TSA não tem o uso estendido {@code timeStamping} crítico, está fora da
     * validade no {@code genTime} ou não é o certificado referido nos atributos assinados.
     */
    INVALID_TSA_CERTIFICATE("invalid_tsa_certificate"),
    /** O algoritmo ou o resumo do carimbo não são os pedidos. */
    MESSAGE_IMPRINT_MISMATCH("message_imprint_mismatch"),
    /** O nonce do carimbo não é o do pedido. */
    NONCE_MISMATCH("nonce_mismatch"),
    /** A resposta foi concedida, mas não traz exatamente um token legível. */
    NO_TOKEN("no_token"),
    /** O {@code genTime} está além do desvio aceito em relação ao relógio da aplicação. */
    SKEW_EXCEEDED("skew_exceeded"),
    /** A política do carimbo não é a aceita na configuração do ambiente. */
    POLICY_MISMATCH("policy_mismatch");

    private final String value;

    Reason(String value) {
      this.value = value;
    }

    public String value() {
      return value;
    }
  }

  private final Reason kind;

  public InvalidTimestampException(TimestampEnvironment environment, Reason reason) {
    super(environment, Objects.requireNonNull(reason, "reason").value(), "Invalid time-stamp");
    this.kind = reason;
  }

  public Reason kind() {
    return kind;
  }

  @Override
  public boolean retryable() {
    return false;
  }
}
