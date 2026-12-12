package archfixtures.validatordeps.privacy;

/** Imita o serviço de chaves do signatário. */
public class KeyService {

  public byte[] subkeys(String keyRef) {
    return new byte[0];
  }
}
