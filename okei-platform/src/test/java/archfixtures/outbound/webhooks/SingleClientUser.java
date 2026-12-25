package archfixtures.outbound.webhooks;

import archfixtures.outbound.shared.outbound.SingleClient;

/** Controle: usa o cliente único. */
public final class SingleClientUser {

  public Object open() {
    return SingleClient.open();
  }
}
