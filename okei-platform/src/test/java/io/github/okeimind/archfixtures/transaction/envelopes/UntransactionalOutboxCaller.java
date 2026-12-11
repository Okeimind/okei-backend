package io.github.okeimind.archfixtures.transaction.envelopes;

import io.github.okeimind.archfixtures.transaction.webhooks.WebhookOutbox;

/** Isca: chama {@code outbox} de {@code webhooks} fora de transação. */
public class UntransactionalOutboxCaller {

  private final WebhookOutbox outbox = new WebhookOutbox();

  public void send() {
    outbox.outbox("sent");
  }
}
