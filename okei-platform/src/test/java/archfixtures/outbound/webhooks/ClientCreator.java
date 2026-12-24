package archfixtures.outbound.webhooks;

import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;

/** Isca: cria um cliente HTTP próprio. É também o segundo salto do {@link TwoHopCaller}. */
public final class ClientCreator {

  private ClientCreator() {}

  public static AutoCloseable open() {
    CloseableHttpClient client = HttpClients.createDefault();
    return client;
  }
}
