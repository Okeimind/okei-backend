package io.github.okeimind.shared.outbound;

import java.util.OptionalInt;

/**
 * Tentativa de saída que falhou. A mensagem traz só o motivo e, no redirecionamento, o código de
 * status. Não leva causa: a exceção do transporte cita o host e o endereço.
 */
public final class OutboundException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /** Motivo da falha, no valor do rótulo {@code reason} da métrica. Lista fechada. */
  public enum Reason {
    /**
     * O nome resolve para algum endereço recusado ou para endereços demais, ou o cliente não pode
     * falar com o nome.
     */
    BLOCKED_ADDRESS("blocked_address"),
    /** Resposta 3xx, que nunca é seguida. */
    REDIRECT("redirect"),
    TIMEOUT("timeout"),
    /** Cabeçalho acima do teto, ou corpo acima do teto quando o chamador precisa dele inteiro. */
    RESPONSE_TOO_LARGE("response_too_large"),
    TLS("tls"),
    /**
     * Nome que não resolve, conexão recusada ou cortada, resposta que não é HTTP, cliente já
     * fechado.
     */
    CONNECT("connect"),
    /** Porta fora da lista. */
    PORT("port");

    private final String value;

    Reason(String value) {
      this.value = value;
    }

    public String value() {
      return value;
    }
  }

  private final Reason reason;
  private final int status;
  private final boolean connecting;

  private OutboundException(Reason reason, int status, boolean connecting) {
    super("outbound attempt failed: " + reason.value() + (status == 0 ? "" : " " + status));
    this.reason = reason;
    this.status = status;
    this.connecting = connecting;
  }

  static OutboundException of(Reason reason) {
    return new OutboundException(reason, 0, false);
  }

  /** Prazo de conexão vencido, antes do prazo total. */
  static OutboundException connectTimeout() {
    return new OutboundException(Reason.TIMEOUT, 0, true);
  }

  static OutboundException redirect(int status) {
    return new OutboundException(Reason.REDIRECT, status, false);
  }

  public Reason reason() {
    return reason;
  }

  /** Código de status recebido, quando a falha é da resposta. */
  public OptionalInt status() {
    return status == 0 ? OptionalInt.empty() : OptionalInt.of(status);
  }

  /** Se o prazo que venceu foi o da conexão. */
  public boolean whileConnecting() {
    return connecting;
  }
}
