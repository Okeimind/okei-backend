package archfixtures.outboxdeps.webhooks;

/** Endpoint de webhook, alvo proibido do escritor do outbox. */
public record WebhookEndpoint(String url) {}
