package io.github.okeimind.shared.outbound;

/** Quem usa o cliente de saída, no valor do rótulo {@code client} da métrica. Lista fechada. */
public enum OutboundUse {
  WEBHOOK("webhook"),
  TSA("tsa");

  private final String value;

  OutboundUse(String value) {
    this.value = value;
  }

  public String value() {
    return value;
  }
}
