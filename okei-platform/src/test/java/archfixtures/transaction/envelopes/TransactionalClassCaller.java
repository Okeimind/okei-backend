package archfixtures.transaction.envelopes;

import archfixtures.transaction.audit.AuditLog;
import archfixtures.transaction.webhooks.WebhookOutbox;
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
