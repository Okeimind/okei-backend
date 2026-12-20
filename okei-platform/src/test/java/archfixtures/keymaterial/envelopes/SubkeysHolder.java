package archfixtures.keymaterial.envelopes;

import archfixtures.keymaterial.privacy.SignerSubkeys;

/** Isca: guarda as subchaves num campo fora da privacy. */
public class SubkeysHolder {
  private SignerSubkeys subkeys;

  public void hold(SignerSubkeys value) {
    this.subkeys = value;
  }

  public boolean holding() {
    return subkeys != null;
  }
}
