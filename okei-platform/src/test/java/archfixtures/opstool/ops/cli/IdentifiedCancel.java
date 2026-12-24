package archfixtures.opstool.ops.cli;

import archfixtures.opstool.envelopes.Archive;
import archfixtures.opstool.envelopes.CancelService;
import archfixtures.opstool.iam.operator.OperatorIdentity;

/** Cumpre a regra: o serviço e a interface injetada rodam dentro da identidade do operador. */
public class IdentifiedCancel {

  private final OperatorIdentity identity;
  private final CancelService cancels;
  private final Archive archive;

  public IdentifiedCancel(OperatorIdentity identity, CancelService cancels, Archive archive) {
    this.identity = identity;
    this.cancels = cancels;
    this.archive = archive;
  }

  public void run(String operator, String envelope) {
    identity.run(
        operator,
        () -> {
          cancels.cancel(envelope);
          archive.archive(envelope);
        });
  }
}
