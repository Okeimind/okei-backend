package io.github.okeimind.spikes.s2.worm;

/**
 * Acesso dos testes ao caminho que acrescenta uma versão a uma chave existente, como faria uma
 * gravação sem a condição num bucket versionado.
 */
public final class WormTestAccess {

  private WormTestAccess() {}

  public static String appendVersion(WormStore worm, String key, byte[] content) {
    return worm.appendVersionWithoutCondition(key, content);
  }
}
