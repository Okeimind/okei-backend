package archfixtures.boundary.envelopes;

import archfixtures.boundary.audit.AuditRecordRepository;

/** Isca: usa um repositório de {@code audit} que está no pacote público. */
public class RepositoryShortcut {

  private final AuditRecordRepository repository = new AuditRecordRepository();

  public void send() {
    repository.save("sent");
  }
}
