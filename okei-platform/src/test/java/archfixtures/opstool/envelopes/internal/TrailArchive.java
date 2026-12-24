package archfixtures.opstool.envelopes.internal;

import archfixtures.opstool.audit.AuditTrail;
import archfixtures.opstool.envelopes.Archive;

public class TrailArchive implements Archive {

  private final AuditTrail audit;

  public TrailArchive(AuditTrail audit) {
    this.audit = audit;
  }

  @Override
  public void archive(String envelope) {
    audit.append(envelope, "envelope.archived");
  }
}
