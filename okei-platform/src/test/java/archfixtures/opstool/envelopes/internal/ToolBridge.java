package archfixtures.opstool.envelopes.internal;

import archfixtures.opstool.ops.cli.Dispatcher;

/** Isca: classe de negócio que depende da ferramenta. */
public class ToolBridge {

  private final Dispatcher dispatcher;

  public ToolBridge(Dispatcher dispatcher) {
    this.dispatcher = dispatcher;
  }

  public void run() {
    dispatcher.dispatch("operator", "envelope");
  }
}
