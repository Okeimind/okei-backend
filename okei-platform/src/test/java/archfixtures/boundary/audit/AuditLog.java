package archfixtures.boundary.audit;

import archfixtures.boundary.audit.internal.AuditEventRepository;

public class AuditLog {

  private final AuditEventRepository repository = new AuditEventRepository();

  public void append(String event) {
    repository.save(event);
  }
}
