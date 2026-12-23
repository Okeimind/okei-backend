package archfixtures.outboxrepo.envelopes;

import archfixtures.outboxrepo.webhooks.OutboxShortcut;

/** Isca em dois saltos: chega ao repositório pelo atalho do módulo webhooks. */
public class EnvelopeCloser {

  private final OutboxShortcut shortcut = new OutboxShortcut();

  public void close() {
    shortcut.write("closed");
  }
}
