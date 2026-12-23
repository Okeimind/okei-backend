package archfixtures.outboxdeps.webhooks.internal.outbox;

import archfixtures.outboxdeps.webhooks.internal.endpoints.EndpointRepository;

/** Filtro por inscrição, no meio do caminho da isca de dois saltos. */
public class TypeFilter {

  private final EndpointRepository endpoints = new EndpointRepository();

  public boolean subscribed(String type) {
    return endpoints.subscribedTypes().contains(type);
  }
}
