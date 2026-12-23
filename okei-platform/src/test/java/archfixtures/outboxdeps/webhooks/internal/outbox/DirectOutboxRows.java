package archfixtures.outboxdeps.webhooks.internal.outbox;

import archfixtures.outboxdeps.webhooks.WebhookEndpoint;

/** Isca: o escritor olha o endpoint antes de gravar. */
public class DirectOutboxRows {

  public boolean write(WebhookEndpoint endpoint) {
    return endpoint.url().isEmpty();
  }
}
