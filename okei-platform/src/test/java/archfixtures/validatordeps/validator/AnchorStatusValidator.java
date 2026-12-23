package archfixtures.validatordeps.validator;

import archfixtures.validatordeps.shared.AnchorStatus;

/** Isca: chega ao job da âncora em dois saltos, por uma classe de {@code shared}. */
public class AnchorStatusValidator {
  private final AnchorStatus status = new AnchorStatus();
}
