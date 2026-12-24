package archfixtures.opstool.ops.cli;

import archfixtures.opstool.audit.ActorContext;
import archfixtures.opstool.audit.AuditActor;
import archfixtures.opstool.audit.AuditTrail;

/** Isca: a ferramenta declara o ator plataforma e grava. */
public class DirectPlatform {

  private final AuditTrail audit;

  public DirectPlatform(AuditTrail audit) {
    this.audit = audit;
  }

  public void run(String envelope) {
    ActorContext.run(AuditActor.platform("ops-tool"), () -> audit.append(envelope, "x.y"));
  }
}
