package io.github.okeimind.shared.outbound;

import java.net.UnknownHostException;

/** Porta fora da lista na hora da conexão. A mensagem não traz o destino. */
final class BlockedPortException extends UnknownHostException {

  private static final long serialVersionUID = 1L;

  BlockedPortException() {
    super("port not allowed");
  }
}
