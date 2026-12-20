package archfixtures.cryptoboundary.privacy;

/** Interface pública de chaves da isca: o caminho permitido. */
public class KeyService {
  public SignerSubkeys subkeys(String keyRef) {
    return new SignerSubkeys();
  }
}
