package archfixtures.validatordeps.shared;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;

public class RemoteDocuments {

  public byte[] fetch(String address) throws IOException {
    try (InputStream in = URI.create(address).toURL().openStream()) {
      return in.readAllBytes();
    }
  }
}
