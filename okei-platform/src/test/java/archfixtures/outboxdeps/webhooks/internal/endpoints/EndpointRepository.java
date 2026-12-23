package archfixtures.outboxdeps.webhooks.internal.endpoints;

import java.util.List;

/** Inscrições dos endpoints, alvo proibido do escritor do outbox. */
public class EndpointRepository {

  public List<String> subscribedTypes() {
    return List.of();
  }
}
