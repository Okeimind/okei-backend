package archfixtures.cryptoboundary.privacy.crypto;

import archfixtures.cryptoboundary.privacy.internal.keys.SignerKeyRepository;

/** Isca: lê a chave embrulhada direto do repositório do keystore. */
public class RepositoryBackedCrypto {
  private final SignerKeyRepository repository = new SignerKeyRepository();

  public int size(String keyRef) {
    return repository.wrappedKey(keyRef).length;
  }
}
