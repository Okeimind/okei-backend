package archfixtures.privacyaudit.audit;

import archfixtures.privacyaudit.privacy.DestructionHook;

/** Controle: a audit implementa o gancho da privacy, na direção permitida. */
public final class DestructionEventHook implements DestructionHook {
  @Override
  public void destroyed(String keyRef) {
    new AuditTrail().append(keyRef);
  }
}
