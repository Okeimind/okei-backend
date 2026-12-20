package archfixtures.auditshape.audit;

import io.github.okeimind.audit.AuditScope;
import java.util.Map;

/** Controle: a trilha que recebe só o escopo, o tipo e os dados. */
public class CompliantTrail {

  public void append(AuditScope scope, String type, Map<String, Object> data) {}
}
