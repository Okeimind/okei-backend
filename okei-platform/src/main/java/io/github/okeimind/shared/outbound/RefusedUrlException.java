package io.github.okeimind.shared.outbound;

/** URL de saída recusada na leitura. A mensagem traz só o motivo, nunca a URL nem parte dela. */
public final class RefusedUrlException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /** Motivo da recusa. Lista fechada. */
  public enum Reason {
    /** Acima do comprimento máximo. */
    TOO_LONG("too_long"),
    /** Controle, espaço, barra invertida ou caractere fora do ASCII depois do host. */
    ILLEGAL_CHARACTER("illegal_character"),
    /** Não tem a forma {@code esquema://host/caminho}. */
    MALFORMED("malformed"),
    /** Usuário ou senha na URL. */
    USER_INFO("user_info"),
    FRAGMENT("fragment"),
    /** Esquema que não é {@code https}. */
    SCHEME("scheme"),
    /** O host é um IP, em qualquer forma de escrita. */
    IP_LITERAL("ip_literal"),
    /** {@code localhost} ou nome reservado. */
    RESERVED_NAME("reserved_name"),
    /** O host não é um nome de domínio. */
    HOST("host"),
    /** Porta inválida ou fora da lista. */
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

  RefusedUrlException(Reason reason) {
    super("outbound URL refused: " + reason.value());
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
