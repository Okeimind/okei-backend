package archfixtures.outboxpayload.webhooks.internal.outbox;

import archfixtures.outboxpayload.envelopes.internal.SignerRepository;
import java.util.UUID;

/** No meio do caminho da isca de dois saltos: lê a referência no repositório do signatário. */
public class ReferenceLookup {

  private final SignerRepository signers = new SignerRepository();

  public String of(UUID signerId) {
    return signers.externalReference(signerId);
  }
}
