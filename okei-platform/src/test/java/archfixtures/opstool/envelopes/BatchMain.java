package archfixtures.opstool.envelopes;

import archfixtures.opstool.audit.ActorContext;
import archfixtures.opstool.audit.AuditActor;

/** Isca: main fora da lista fixa, que ainda declara o ator plataforma. */
public final class BatchMain {

  private BatchMain() {}

  public static void main(String[] args) {
    ActorContext.run(AuditActor.platform("batch"), () -> {});
  }
}
