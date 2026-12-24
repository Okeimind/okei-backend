package archfixtures.outbound.shared.outbound;

import org.apache.hc.client5.http.impl.classic.HttpClients;

/** Controle: o pacote do cliente único pode criar o cliente. */
public final class SingleClient {

  private SingleClient() {}

  public static Object open() {
    return HttpClients.createDefault();
  }
}
