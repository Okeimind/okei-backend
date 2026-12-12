package archfixtures.validatordeps.validator;

import archfixtures.validatordeps.shared.StampedDocuments;

/** Isca: chega ao adaptador da TSA por uma classe de {@code shared}. */
public class StampedDocumentsValidator {
  private final StampedDocuments documents = new StampedDocuments();
}
