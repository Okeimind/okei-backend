package archfixtures.transaction.envelopes;

import archfixtures.transaction.audit.AuditLog;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Isca: {@code @Transactional} com {@code NEVER} roda sem transação. */
public class NeverPropagationCaller {

  private final AuditLog auditLog = new AuditLog();

  @Transactional(propagation = Propagation.NEVER)
  public void send() {
    auditLog.append("sent");
  }
}
