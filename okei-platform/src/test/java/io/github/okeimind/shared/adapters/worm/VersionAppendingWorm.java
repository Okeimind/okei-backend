package io.github.okeimind.shared.adapters.worm;

import io.github.okeimind.shared.InvalidWormKeyException;
import io.github.okeimind.shared.WormObjectExistsException;
import io.github.okeimind.shared.WormPort;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Duplo de teste da {@link WormPort}, em memória, que também acrescenta versões a uma chave que já
 * existe, como uma gravação sem a condição num bucket versionado. Existe só nos testes.
 */
public final class VersionAppendingWorm implements WormPort {

  private final Map<String, List<byte[]>> objects = new TreeMap<>();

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
}
