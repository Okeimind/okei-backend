package archfixtures.validatordeps.validator;

import archfixtures.validatordeps.shared.TimestampPort;

/** Isca: depende da porta do carimbo do tempo. */
public class TimestampingValidator {
  private final TimestampPort port;

  public TimestampingValidator(TimestampPort port) {
    this.port = port;
  }
}
