package archfixtures.outboxpayload.envelopes.internal;

/** Entidade do envelope, com dado do integrador. */
public record EnvelopeRow(String externalReference, String cancelReason) {}
