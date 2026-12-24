package archfixtures.opstool.ops.cli;

import archfixtures.opstool.audit.ActorType;
import archfixtures.opstool.audit.AuditActor;

/** Isca: a ferramenta monta o ator plataforma pela constante. */
public class PlatformByEnum {

  public AuditActor actor() {
    return new AuditActor(ActorType.PLATFORM, "ops-tool");
  }
}
