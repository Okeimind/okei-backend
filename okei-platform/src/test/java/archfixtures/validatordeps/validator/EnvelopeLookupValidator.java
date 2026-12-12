package archfixtures.validatordeps.validator;

import archfixtures.validatordeps.envelopes.EnvelopeSummary;

/** Isca: usa um módulo fora da lista branca do validator. */
public class EnvelopeLookupValidator {

  private final EnvelopeSummary summary = new EnvelopeSummary("e1");
}
