package archfixtures.validatordeps.shared;

import archfixtures.validatordeps.shared.adapters.tsa.TsaClient;

/** Classe de shared que usa o adaptador da TSA. */
public class StampedDocuments {
  private final TsaClient client = new TsaClient();

  public byte[] stamp(byte[] digest) {
    return client.stamp(digest);
  }
}
