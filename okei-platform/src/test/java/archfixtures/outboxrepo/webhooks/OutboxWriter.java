package archfixtures.outboxrepo.webhooks;

/** Interface pública do escritor. */
public interface OutboxWriter {

  void outbox(String row);
}
