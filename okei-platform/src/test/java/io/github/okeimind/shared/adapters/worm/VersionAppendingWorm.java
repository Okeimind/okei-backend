package io.github.okeimind.shared.adapters.worm;

import io.github.okeimind.shared.InvalidWormKeyException;
import io.github.okeimind.shared.WormBucketLock;
import io.github.okeimind.shared.WormEnvironment;
import io.github.okeimind.shared.WormLockMode;
import io.github.okeimind.shared.WormObjectExistsException;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.WormRetention;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Duplo de teste da {@link WormPort}, em memória, que também acrescenta versões a uma chave que já
 * existe, como uma gravação sem a condição num bucket versionado, e reporta a retenção e o bloqueio
 * que o teste mandar. Representa quem controla o provedor. Existe só nos testes.
 *
 * <p>Sem nada configurado, reporta o bucket de cada ambiente em modo compliance com retenção padrão
 * de {@link #DEFAULT_RETENTION} e cada versão em modo compliance até {@link #RETAIN_UNTIL}.
 */
public final class VersionAppendingWorm implements WormPort {

  /** Retenção padrão do bucket reportada por padrão. */
  public static final Duration DEFAULT_RETENTION = Duration.ofDays(3653);

  /** Fim da retenção de cada versão reportado por padrão. */
  public static final Instant RETAIN_UNTIL = Instant.parse("2037-01-01T00:00:00Z");

  private final Map<String, List<byte[]>> objects = new TreeMap<>();
  private final Map<WormEnvironment, WormBucketLock> locks = new EnumMap<>(WormEnvironment.class);
  private final Map<String, WormRetention> retentions = new HashMap<>();
  private WormRetention defaultRetention = new WormRetention(WormLockMode.COMPLIANCE, RETAIN_UNTIL);

  @Override
  public synchronized String putIfAbsent(String key, byte[] content) {
    WormPort.requireValidKey(key);
    if (objects.containsKey(key)) {
      throw new WormObjectExistsException();
    }
    objects.put(key, new ArrayList<>(List.of(content.clone())));
    return "1";
  }

  /** Gravação sem a condição: cria a versão seguinte e devolve o identificador dela. */
  public synchronized String appendVersion(String key, byte[] content) {
    WormPort.requireValidKey(key);
    List<byte[]> versions = objects.get(key);
    if (versions == null) {
      throw new IllegalArgumentException("no object under the key");
    }
    versions.add(content.clone());
    return String.valueOf(versions.size());
  }

  /** Bloqueio que o bucket do ambiente passa a reportar. */
  public synchronized VersionAppendingWorm bucketLock(
      WormEnvironment environment, WormBucketLock lock) {
    locks.put(environment, lock);
    return this;
  }

  /** Retenção que toda versão sem retenção própria passa a reportar. */
  public synchronized VersionAppendingWorm retentionOfEveryVersion(WormRetention retention) {
    defaultRetention = retention;
    return this;
  }

  /** Retenção que uma versão passa a reportar. */
  public synchronized VersionAppendingWorm retention(
      String key, String versionId, WormRetention retention) {
    retentions.put(key + "#" + versionId, retention);
    return this;
  }

  @Override
  public synchronized Optional<byte[]> read(String key, String versionId) {
    WormPort.requireValidKey(key);
    List<byte[]> versions = objects.getOrDefault(key, List.of());
    for (int i = 0; i < versions.size(); i++) {
      if (String.valueOf(i + 1).equals(versionId)) {
        return Optional.of(versions.get(i).clone());
      }
    }
    return Optional.empty();
  }

  @Override
  public synchronized List<String> list(String prefix) {
    if (prefix.startsWith("/") || prefix.contains("..")) {
      throw new InvalidWormKeyException();
    }
    return objects.keySet().stream().filter(key -> key.startsWith(prefix)).toList();
  }

  @Override
  public synchronized List<String> versions(String key) {
    WormPort.requireValidKey(key);
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < objects.getOrDefault(key, List.of()).size(); i++) {
      ids.add(String.valueOf(i + 1));
    }
    return ids;
  }

  @Override
  public synchronized Optional<WormRetention> retention(String key, String versionId) {
    if (!versions(key).contains(versionId)) {
      return Optional.empty();
    }
    return Optional.of(retentions.getOrDefault(key + "#" + versionId, defaultRetention));
  }

  @Override
  public synchronized WormBucketLock bucketLock(WormEnvironment environment) {
    return locks.getOrDefault(
        environment, new WormBucketLock(WormLockMode.COMPLIANCE, DEFAULT_RETENTION));
  }
}
