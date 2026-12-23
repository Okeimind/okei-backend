package archfixtures.outboxrepo.envelopes;

import archfixtures.outboxrepo.webhooks.OutboxWriter;

/** Usa só a interface pública do escritor. */
public class EnvelopeService {

  private final OutboxWriter writer;

  public EnvelopeService(OutboxWriter writer) {
    this.writer = writer;
  }

  public void create() {
    writer.outbox("created");
  }
}
