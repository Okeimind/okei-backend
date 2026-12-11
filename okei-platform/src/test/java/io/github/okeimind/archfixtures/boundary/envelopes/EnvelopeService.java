package io.github.okeimind.archfixtures.boundary.envelopes;

import io.github.okeimind.archfixtures.boundary.audit.AuditLog;

public class EnvelopeService {

  private final AuditLog auditLog = new AuditLog();

  public void send() {
    auditLog.append("sent");
  }
}
