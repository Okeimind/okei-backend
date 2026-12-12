package archfixtures.validatordeps.validator;

import archfixtures.validatordeps.shared.WormPort;

/** Isca: depende da porta da WORM. */
public class WormReadingValidator {
  private final WormPort worm;

  public WormReadingValidator(WormPort worm) {
    this.worm = worm;
  }
}
