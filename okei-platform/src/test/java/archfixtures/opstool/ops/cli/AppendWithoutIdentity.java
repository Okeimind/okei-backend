package archfixtures.opstool.ops.cli;

import archfixtures.opstool.audit.AuditTrail;

/** Isca: a ferramenta grava na trilha dentro de uma lambda, sem a identidade. */
public class AppendWithoutIdentity {

  private final AuditTrail audit;

  public AppendWithoutIdentity(AuditTrail audit) {
    this.audit = audit;
  }

  public Runnable later(String envelope) {
    return () -> audit.append(envelope, "x.y");
  }
}
