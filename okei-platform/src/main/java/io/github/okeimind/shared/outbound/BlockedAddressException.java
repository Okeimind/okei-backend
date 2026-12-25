package io.github.okeimind.shared.outbound;

import java.net.UnknownHostException;

/** A guarda recusou o destino. A mensagem não traz o nome nem o endereço. */
final class BlockedAddressException extends UnknownHostException {

  private static final long serialVersionUID = 1L;

  BlockedAddressException() {
    super("address not approved");
  }
}
