package archfixtures.opstool.webhooks;

import archfixtures.opstool.envelopes.internal.ToolBridge;

/** Isca em dois saltos: o módulo chega à ferramenta por outra classe. */
public class UsesTheTool {

  private final ToolBridge bridge;

  public UsesTheTool(ToolBridge bridge) {
    this.bridge = bridge;
  }

  public void run() {
    bridge.run();
  }
}
