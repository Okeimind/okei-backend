package archfixtures.opstool.ops.cli;

import archfixtures.opstool.iam.operator.OperatorIdentity;
import archfixtures.opstool.privacy.Purger;

/** Isca em dois saltos: o serviço chamado declara plataforma, mesmo dentro da identidade. */
public class TwoHopPlatform {

  private final OperatorIdentity identity;
  private final Purger purger;

  public TwoHopPlatform(OperatorIdentity identity, Purger purger) {
    this.identity = identity;
    this.purger = purger;
  }

  public void run(String operator, String envelope) {
    identity.run(operator, () -> purger.purge(envelope));
  }
}
