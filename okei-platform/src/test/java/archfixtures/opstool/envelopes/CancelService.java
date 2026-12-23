package archfixtures.opstool.envelopes;

import archfixtures.opstool.audit.AuditTrail;

/** Serviço de negócio que grava na trilha: o segundo salto das ferramentas. */
public class CancelService {

  private final AuditTrail audit;

  public CancelService(AuditTrail audit) {
    this.audit = audit;
  }

  public void cancel(String envelope) {
    audit.append(envelope, "envelope.canceled");
  }
}
