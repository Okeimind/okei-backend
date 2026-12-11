package archfixtures.validatordeps.validator;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;

/** Isca: abre uma URL. */
public class UrlOpeningValidator {

  public byte[] fetch(String address) throws IOException {
    try (InputStream in = URI.create(address).toURL().openStream()) {
      return in.readAllBytes();
    }
  }
}
