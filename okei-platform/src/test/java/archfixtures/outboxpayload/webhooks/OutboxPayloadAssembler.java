package archfixtures.outboxpayload.webhooks;

import archfixtures.outboxpayload.envelopes.internal.EnvelopeRow;

/** Isca: o montador recebe a entidade do envelope. */
public class OutboxPayloadAssembler {

  public String assemble(EnvelopeRow envelope) {
    return envelope.externalReference();
  }
}
