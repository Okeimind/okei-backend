package archfixtures.transaction.envelopes;

import archfixtures.transaction.audit.AuditLog;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Isca: {@code SUPPORTS} sem transação em curso roda sem transação. */
public class SupportsPropagationCaller {

  private final AuditLog auditLog = new AuditLog();

  @Transactional(propagation = Propagation.SUPPORTS)
  public void send() {
    auditLog.append("sent");
  }
}
