package io.github.okeimind.archfixtures.validatordeps.validator;

import io.github.okeimind.archfixtures.validatordeps.webhooks.WebhookOutbox;

/** Isca: depende do módulo {@code webhooks}. */
public class WebhookNotifyingValidator {

  private final WebhookOutbox outbox = new WebhookOutbox();
}
