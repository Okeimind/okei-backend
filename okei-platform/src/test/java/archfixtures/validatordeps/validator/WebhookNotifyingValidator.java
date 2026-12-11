package archfixtures.validatordeps.validator;

import archfixtures.validatordeps.webhooks.WebhookOutbox;

/** Isca: depende do módulo {@code webhooks}. */
public class WebhookNotifyingValidator {

  private final WebhookOutbox outbox = new WebhookOutbox();
}
