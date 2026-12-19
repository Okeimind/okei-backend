package archfixtures.privacyaudit.privacy;

/** Ponto de extensão da privacy, implementado fora dela. */
public interface DestructionHook {
  void destroyed(String keyRef);
}
