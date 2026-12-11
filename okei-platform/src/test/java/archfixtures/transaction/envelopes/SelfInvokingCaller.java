package archfixtures.transaction.envelopes;

import archfixtures.transaction.audit.AuditLog;
import org.springframework.transaction.annotation.Transactional;

/**
 * Isca: {@code send} chama {@code record} pela própria instância, sem passar pelo proxy do Spring,
 * e o {@code append} roda sem transação.
 */
public class SelfInvokingCaller {

  private final AuditLog auditLog = new AuditLog();

  public void send() {
    record("sent");
  }

  @Transactional
  public void record(String event) {
    auditLog.append(event);
  }
}
