package archfixtures.opstool.ops.cli;

import archfixtures.opstool.iam.internal.OperatorRows;

/** Isca: a ferramenta usa o pacote interno de outro módulo. */
public class InternalShortcut {

  public String status(OperatorRows rows) {
    return rows.status("x");
  }
}
