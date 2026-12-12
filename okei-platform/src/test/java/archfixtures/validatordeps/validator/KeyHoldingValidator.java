package archfixtures.validatordeps.validator;

import archfixtures.validatordeps.shared.SignerKeyLookup;

/**
 * Isca em dois saltos: depende só de uma classe de shared, que chama o serviço de chaves. A lista
 * branca, que vê a dependência direta, aceita; a regra transitiva recusa.
 */
public class KeyHoldingValidator {
  private final SignerKeyLookup lookup = new SignerKeyLookup();

  public byte[] check(String keyRef) {
    return lookup.lookup(keyRef);
  }
}
