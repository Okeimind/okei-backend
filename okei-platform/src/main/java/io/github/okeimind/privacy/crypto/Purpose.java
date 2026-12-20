package io.github.okeimind.privacy.crypto;

import io.github.okeimind.privacy.SignerSubkeys;
import java.util.function.Function;

/** Uso de cada subchave do signatário. */
enum Purpose {
  TRAIL_HMAC(SignerSubkeys::trailHmac),
  FIELD(SignerSubkeys::fieldEncryption),
  IMAGE(SignerSubkeys::imageEncryption);

  private final Function<SignerSubkeys, byte[]> select;

  Purpose(Function<SignerSubkeys, byte[]> select) {
    this.select = select;
  }

  /** Cópia da subchave deste uso; quem recebe zera o array. */
  byte[] select(SignerSubkeys subkeys) {
    return select.apply(subkeys);
  }
}
