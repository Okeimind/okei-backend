package archfixtures.transaction.envelopes;

import archfixtures.transaction.audit.AuditLog;
import org.springframework.transaction.annotation.Transactional;

/**
 * Isca: o método do meio é {@code @Transactional}, mas {@code send}, sem transação, o chama pela
 * própria instância; a anotação do meio não vale sem o proxy.
 */
public class TransactionalMiddleSelfInvokingCaller {

  private final AuditLog auditLog = new AuditLog();

  public void send() {
    prepare("sent");
  }

  @Transactional
  public void prepare(String event) {
    record(event);
  }

  @Transactional
  public void record(String event) {
    auditLog.append(event);
  }
}
