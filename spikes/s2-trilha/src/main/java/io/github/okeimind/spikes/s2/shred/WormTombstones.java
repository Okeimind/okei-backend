package io.github.okeimind.spikes.s2.shred;

import io.github.okeimind.spikes.s2.jcs.Jcs;
import io.github.okeimind.spikes.s2.jcs.JsonText;
import io.github.okeimind.spikes.s2.worm.WormStore;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Lápides como objetos do {@link WormStore}, um por chave, em {@code tombstones/<key_ref>.json},
 * com o JSON canônico (JCS) de {@code key_ref}, {@code destroyed_at} e {@code reason}.
 */
public final class WormTombstones {

  static final String PREFIX = "tombstones";

  private final WormStore worm;

  public WormTombstones(WormStore worm) {
    this.worm = Objects.requireNonNull(worm, "worm");
  }

  static String key(UUID keyRef) {
    return PREFIX + "/" + keyRef + ".json";
  }

  /**
   * Grava a lápide, se ainda não há objeto para a chave. Com o objeto já gravado, mantém o
   * primeiro: a WORM recusa a sobrescrita, e repetir a destruição não falha.
   */
  public void write(Tombstone tombstone) {
    String key = key(tombstone.keyRef());
    if (worm.exists(key)) {
      return;
    }
    Map<String, @Nullable Object> json = new LinkedHashMap<>();
    json.put("key_ref", tombstone.keyRef().toString());
    json.put("destroyed_at", tombstone.destroyedAt().toString());
    json.put("reason", tombstone.reason().code());
    worm.put(key, Jcs.canonicalize(json));
  }

  public boolean exists(UUID keyRef) {
    return worm.exists(key(keyRef));
  }

  /** Todas as lápides gravadas, por {@code key_ref}. */
  public Map<UUID, Tombstone> all() {
    Map<UUID, Tombstone> tombstones = new LinkedHashMap<>();
    for (String key : worm.list(PREFIX)) {
      byte[] content = worm.read(key).orElseThrow();
      Map<String, @Nullable Object> json =
          JsonText.parseObject(new String(content, StandardCharsets.UTF_8));
      UUID keyRef = UUID.fromString(String.valueOf(json.get("key_ref")));
      if (!key.equals(key(keyRef))) {
        throw new IllegalStateException("tombstone object does not match its key");
      }
      tombstones.put(
          keyRef,
          new Tombstone(
              keyRef,
              Instant.parse(String.valueOf(json.get("destroyed_at"))),
              Tombstone.Reason.ofCode(String.valueOf(json.get("reason")))));
    }
    return tombstones;
  }
}
