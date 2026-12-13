package archfixtures.privacyaudit.privacy;

import archfixtures.privacyaudit.audit.AuditTrail;

/** Isca: a privacy chamando a trilha direto, na direção proibida. */
public final class DestructionEvents {
  private final AuditTrail trail = new AuditTrail();

  public void destroyed() {
    trail.append("signer.key_destroyed");
  }
}
