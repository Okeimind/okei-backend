package io.github.okeimind.privacy.internal.keys;

import io.github.okeimind.privacy.DestructionReason;
import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.Tombstone;
import io.github.okeimind.shared.Jcs;
import io.github.okeimind.shared.WormObjectExistsException;
import io.github.okeimind.shared.WormPort;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Lápides da WORM, em {@code tombstones/{ambiente}/{key_ref}}: o JCS de {@code key_ref}, {@code
 * destroyed_at} (ISO-8601 em UTC, com milissegundos) e {@code reason}, e nada mais. A gravação é só
 * se a chave não existir, conferido antes de gravar; a leitura usa a versão mais antiga.
 */
public final class WormTombstones {

  static final DateTimeFormatter INSTANT =
      DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

  /** Lápide lida da WORM: o ambiente da chave, a lápide e quantas versões a chave tem. */
  public record Stored(KeyEnvironment environment, Optional<Tombstone> tombstone, int versions) {}

  private final WormPort worm;

  public WormTombstones(WormPort worm) {
    this.worm = worm;
  }

  /** Bytes do objeto da lápide. */
  public static byte[] content(Tombstone tombstone) {
    Map<String, Object> object = new LinkedHashMap<>();
    object.put("key_ref", tombstone.keyRef().toString());
    object.put("destroyed_at", INSTANT.format(tombstone.destroyedAt()));
    object.put("reason", tombstone.reason().value());
    return Jcs.canonicalize(object);
  }

  /** Lê o objeto; vazio se não tem exatamente os três campos válidos. */
  static Optional<Tombstone> parse(byte[] content) {
    try {
      if (!(Jcs.parse(new String(content, StandardCharsets.UTF_8)) instanceof Map<?, ?> object)
          || object.size() != 3
          || !(object.get("key_ref") instanceof String keyRef)
          || !(object.get("destroyed_at") instanceof String destroyedAt)
          || !(object.get("reason") instanceof String reason)) {
        return Optional.empty();
      }
      return Optional.of(
          new Tombstone(
              UUID.fromString(keyRef),
              Instant.from(INSTANT.parse(destroyedAt)),
              DestructionReason.fromValue(reason)));
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  /**
   * Grava a lápide só se a chave não existir. A chave é lida antes: sem escrita condicional no
   * provedor, uma gravação repetida é recusada só depois de deixar uma segunda versão, que fica até
   * o fim da retenção. Duas chamadas simultâneas ainda podem gravar as duas nesse modo.
   *
   * @return vazio quando gravou agora; a lápide que já estava, quando a chave existia
   */
  public Optional<Tombstone> putIfAbsent(KeyEnvironment environment, Tombstone tombstone) {
    String key = TombstoneWormKeys.of(environment, tombstone.keyRef());
    Stored stored = read(key);
    if (stored.versions() > 0) {
      return Optional.of(stored.tombstone().orElse(tombstone));
    }
    try {
      worm.putIfAbsent(key, content(tombstone));
      return Optional.empty();
    } catch (WormObjectExistsException e) {
      return Optional.of(read(key).tombstone().orElse(tombstone));
    }
  }

  /** A lápide de uma chave, se existe. */
  public Optional<Stored> find(KeyEnvironment environment, UUID keyRef) {
    String key = TombstoneWormKeys.of(environment, keyRef);
    return worm.versions(key).isEmpty() ? Optional.empty() : Optional.of(read(key));
  }

  /** Todas as lápides de {@code tombstones/}, por {@code key_ref}. */
  public Map<UUID, Stored> all() {
    Map<UUID, Stored> stored = new LinkedHashMap<>();
    for (String key : worm.list(TombstoneWormKeys.PREFIX)) {
      String[] segments = key.split("/");
      if (segments.length != 3) {
        continue;
      }
      UUID keyRef;
      KeyEnvironment environment;
      try {
        environment = KeyEnvironment.fromValue(segments[1]);
        keyRef = UUID.fromString(segments[2]);
      } catch (IllegalArgumentException e) {
        continue;
      }
      stored.put(keyRef, read(key));
    }
    return stored;
  }

  private Stored read(String key) {
    String[] segments = key.split("/");
    KeyEnvironment environment = KeyEnvironment.fromValue(segments[1]);
    List<String> versions = new ArrayList<>(worm.versions(key));
    if (versions.isEmpty()) {
      return new Stored(environment, Optional.empty(), 0);
    }
    Optional<Tombstone> oldest = worm.read(key, versions.getFirst()).flatMap(WormTombstones::parse);
    return new Stored(environment, oldest, versions.size());
  }

  @Override
  public String toString() {
    return "WormTombstones";
  }
}
