package archfixtures.opstool.privacy;

import archfixtures.opstool.audit.ActorContext;
import archfixtures.opstool.audit.AuditActor;

/** Serviço que declara o ator plataforma: o segundo salto da isca de plataforma. */
public class Purger {

  public void purge(String envelope) {
    ActorContext.run(AuditActor.platform("purge-job"), () -> {});
  }
}
