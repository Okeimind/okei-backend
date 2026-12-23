package archfixtures.outboxpayload.envelopes.internal;

import java.util.UUID;

/** Repositório do signatário, com a referência do integrador. */
public class SignerRepository {

  public String externalReference(UUID signerId) {
    return "ref-" + signerId;
  }
}
