package archfixtures.outboxrepo.webhooks.internal.outbox;

/** O escritor, único que usa o repositório. */
public class OutboxRows {

  private final OutboxRepository repository = new OutboxRepository();

  public void write(String row) {
    repository.insert(row);
  }
}
