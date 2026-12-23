package io.github.okeimind.audit.anchor;

import io.github.okeimind.shared.WormPort;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Acesso da âncora à {@link WormPort}: a única classe do pacote que fala com a porta, e só monta
 * chaves de {@code checkpoints/{ambiente}/}, uma por id, com o id em 20 dígitos.
 */
final class CheckpointWorm {

  static final String PREFIX = "checkpoints";
  static final Set<String> ENVIRONMENTS = Set.of("production", "sandbox");

  private static final Pattern ID = Pattern.compile("[0-9]{20}");

  /** A última chave do prefixo do ambiente, ou nenhuma; inválida quando alguma chave não é id. */
  record Listing(OptionalLong lastId, boolean invalidKey) {}

  private final WormPort worm;

  CheckpointWorm(WormPort worm) {
    this.worm = Objects.requireNonNull(worm, "worm");
  }

  /** Prefixo dos checkpoints do ambiente, com a barra final. */
  static String prefix(String environment) {
    if (!ENVIRONMENTS.contains(environment)) {
      throw new IllegalArgumentException("unknown environment");
    }
    return PREFIX + "/" + environment + "/";
  }

  /** Chave do checkpoint do ambiente. */
  static String key(String environment, long id) {
    if (id < 1) {
      throw new IllegalArgumentException("checkpoint ids start at 1");
    }
    return prefix(environment) + String.format("%020d", id);
  }

  /** Lista o prefixo do ambiente e devolve o id da última chave. */
  Listing last(String environment) {
    String prefix = prefix(environment);
    List<String> keys = worm.list(prefix);
    boolean invalid = false;
    long last = 0;
    for (String key : keys) {
      String rest = key.substring(Math.min(prefix.length(), key.length()));
      if (!key.startsWith(prefix) || !ID.matcher(rest).matches()) {
        invalid = true;
        continue;
      }
      long id = Long.parseLong(rest);
      if (id < 1) {
        invalid = true;
        continue;
      }
      last = Math.max(last, id);
    }
    return new Listing(last == 0 ? OptionalLong.empty() : OptionalLong.of(last), invalid);
  }

  /** Versões do objeto do checkpoint, da mais antiga para a mais nova. */
  List<String> versions(String environment, long id) {
    return worm.versions(key(environment, id));
  }

  /** Conteúdo de uma versão do objeto. */
  Optional<byte[]> read(String environment, long id, String versionId) {
    return worm.read(key(environment, id), versionId);
  }

  /**
   * Grava o objeto só se a chave não existir.
   *
   * @return o identificador da versão gravada
   * @throws io.github.okeimind.shared.WormObjectExistsException se a chave já existe
   */
  String putIfAbsent(String environment, long id, byte[] content) {
    return worm.putIfAbsent(key(environment, id), content);
  }
}
