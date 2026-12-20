package archfixtures.validatordeps.validator;

import archfixtures.validatordeps.shared.FieldReader;

/**
 * Isca em dois saltos: depende só de uma classe de shared, que chama a cifra de campo. A lista
 * branca, que vê a dependência direta, aceita; a regra transitiva recusa.
 */
public class FieldReadingValidator {
  private final FieldReader reader = new FieldReader();

  public String signerName(String keyRef, byte[] ciphertext) {
    return reader.read(keyRef, ciphertext);
  }
}
