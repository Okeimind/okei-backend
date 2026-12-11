package archfixtures.boundary.envelopes;

import archfixtures.boundary.audit.AuditCheckpoint;

/** Isca: usa uma entidade de {@code audit}. */
public class EntityShortcut {

  private final AuditCheckpoint checkpoint = new AuditCheckpoint();
}
