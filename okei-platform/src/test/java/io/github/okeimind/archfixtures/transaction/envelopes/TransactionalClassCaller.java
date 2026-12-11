package io.github.okeimind.archfixtures.transaction.envelopes;

import io.github.okeimind.archfixtures.transaction.audit.AuditLog;
import io.github.okeimind.archfixtures.transaction.webhooks.WebhookOutbox;
import org.springframework.transaction.annotation.Transactional;

@Transactional
public class TransactionalClassCaller {

  private final AuditLog auditLog = new AuditLog();
  private final WebhookOutbox outbox = new WebhookOutbox();

  public void send() {
    auditLog.append("sent");
    outbox.outbox("sent");
  }
}
