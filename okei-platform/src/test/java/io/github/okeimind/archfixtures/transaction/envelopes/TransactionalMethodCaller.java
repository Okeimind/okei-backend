package io.github.okeimind.archfixtures.transaction.envelopes;

import io.github.okeimind.archfixtures.transaction.audit.AuditLog;
import io.github.okeimind.archfixtures.transaction.webhooks.WebhookOutbox;
import java.util.List;
import org.springframework.transaction.annotation.Transactional;

public class TransactionalMethodCaller {

  private final AuditLog auditLog = new AuditLog();
  private final WebhookOutbox outbox = new WebhookOutbox();

  @Transactional
  public void send() {
    auditLog.append("sent");
    outbox.outbox("sent");
  }

  @Transactional
  public void sendAll(List<String> events) {
    events.forEach(event -> auditLog.append(event));
  }
}
