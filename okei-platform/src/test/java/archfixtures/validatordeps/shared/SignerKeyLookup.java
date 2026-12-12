package archfixtures.validatordeps.shared;

import archfixtures.validatordeps.privacy.KeyService;

/** Classe de shared que chama o serviço de chaves: o segundo salto da isca. */
public class SignerKeyLookup {
  private final KeyService keys = new KeyService();

  public byte[] lookup(String keyRef) {
    return keys.subkeys(keyRef);
  }
}
