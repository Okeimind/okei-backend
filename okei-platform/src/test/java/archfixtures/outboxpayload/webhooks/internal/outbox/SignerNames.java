package archfixtures.outboxpayload.webhooks.internal.outbox;

import archfixtures.outboxpayload.signing.Signer;

/** No meio do caminho da isca de dois saltos: lê o signatário. */
public class SignerNames {

  public String of(Signer signer) {
    return signer.name();
  }
}
