package archfixtures.outboxpayload.webhooks.internal.outbox;

import archfixtures.outboxpayload.signing.Signer;

/** Isca em dois saltos: chega ao signatário pelo {@link SignerNames}. */
public class SignerPayloadRows {

  private final SignerNames names = new SignerNames();

  public String write() {
    return names.of(new Signer("signer"));
  }
}
