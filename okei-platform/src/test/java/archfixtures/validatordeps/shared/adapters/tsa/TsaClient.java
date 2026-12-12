package archfixtures.validatordeps.shared.adapters.tsa;

/** Imita o adaptador da TSA, que o validator não pode alcançar. */
public class TsaClient {
  public byte[] stamp(byte[] digest) {
    return digest;
  }
}
