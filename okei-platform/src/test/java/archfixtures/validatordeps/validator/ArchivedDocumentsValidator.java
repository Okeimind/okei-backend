package archfixtures.validatordeps.validator;

import archfixtures.validatordeps.shared.ArchivedDocuments;

/** Isca em dois saltos: chega a um adaptador da WORM por uma classe de {@code shared}. */
public class ArchivedDocumentsValidator {
  private final ArchivedDocuments documents = new ArchivedDocuments();
}
