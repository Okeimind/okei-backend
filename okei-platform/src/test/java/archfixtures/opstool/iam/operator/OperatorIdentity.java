package archfixtures.opstool.iam.operator;

import archfixtures.opstool.audit.ActorContext;
import archfixtures.opstool.audit.AuditActor;
import java.util.function.Supplier;

/** O mecanismo: declara o ator operador, e por isso a busca não entra aqui. */
public final class OperatorIdentity {

  public <T> T call(String operator, Supplier<T> work) {
    return ActorContext.call(AuditActor.operator(operator), work);
  }

  public void run(String operator, Runnable work) {
    ActorContext.run(AuditActor.operator(operator), work);
  }
}
