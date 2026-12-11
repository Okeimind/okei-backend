package archfixtures.boundary.envelopes;

import archfixtures.boundary.audit.AuditLog;

public class EnvelopeService {

  private final AuditLog auditLog = new AuditLog();

  public void send() {
    auditLog.append("sent");
  }
}
