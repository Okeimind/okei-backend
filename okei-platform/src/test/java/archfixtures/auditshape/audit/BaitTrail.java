package archfixtures.auditshape.audit;

import io.github.okeimind.audit.AuditActor;
import io.github.okeimind.audit.AuditScope;
import java.util.Map;
import java.util.UUID;

/** Isca: trilha que aceita o ator e o {@code on_behalf_of} do chamador. */
public class BaitTrail {

  public void append(AuditScope scope, String type, Map<String, Object> data, AuditActor actor) {}

  public void appendOnBehalf(AuditScope scope, String type, UUID onBehalfOf) {}

  public void appendAs(AuditScope scope, String actorType, String actorId) {}
}
