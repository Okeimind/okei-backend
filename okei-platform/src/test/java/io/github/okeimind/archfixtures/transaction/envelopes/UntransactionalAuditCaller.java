package io.github.okeimind.archfixtures.transaction.envelopes;

import io.github.okeimind.archfixtures.transaction.audit.AuditLog;

/** Isca: chama {@code append} de {@code audit} fora de transação. */
public class UntransactionalAuditCaller {

  private final AuditLog auditLog = new AuditLog();

  public void send() {
    auditLog.append("sent");
  }
}
