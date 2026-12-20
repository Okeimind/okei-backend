package archfixtures.keymaterial.privacy;

import java.util.UUID;

/** Serviço de chaves da isca: {@code create} é livre fora da privacy, {@code subkeys} não. */
public class KeyService {
  public UUID create(UUID accountId) {
    return accountId;
  }

  public SignerSubkeys subkeys(UUID keyRef) {
    return new SignerSubkeys();
  }
}
