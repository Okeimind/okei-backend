package archfixtures.boundary.envelopes;

import archfixtures.boundary.audit.internal.AuditEventRepository;

/** Isca: usa o repositório interno de {@code audit} sem passar pela interface pública. */
public class AuditShortcut {

  private final AuditEventRepository repository = new AuditEventRepository();

  public void send() {
    repository.save("sent");
  }
}
