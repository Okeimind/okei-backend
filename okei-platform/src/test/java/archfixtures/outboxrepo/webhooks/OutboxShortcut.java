package archfixtures.outboxrepo.webhooks;

import archfixtures.outboxrepo.webhooks.internal.outbox.OutboxRepository;

/** Isca: outra classe do módulo grava direto no repositório. */
public class OutboxShortcut {

  private final OutboxRepository repository = new OutboxRepository();

  public void write(String row) {
    repository.insert(row);
  }
}
