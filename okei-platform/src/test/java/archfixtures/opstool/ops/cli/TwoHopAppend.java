package archfixtures.opstool.ops.cli;

import archfixtures.opstool.envelopes.CancelService;

/** Isca em dois saltos: a ferramenta chama o serviço que grava, sem a identidade. */
public class TwoHopAppend {

  private final CancelService cancels;

  public TwoHopAppend(CancelService cancels) {
    this.cancels = cancels;
  }

  public void run(String envelope) {
    cancels.cancel(envelope);
  }
}
