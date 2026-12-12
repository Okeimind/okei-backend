package io.github.okeimind.privacy.internal.keys;

import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.shared.WormPort;
import java.util.UUID;

/**
 * Chaves da WORM que a {@code privacy} monta: só {@code tombstones/{ambiente}/{key_ref}}. O prefixo
 * {@code checkpoints/} é da {@code audit}.
 */
public final class TombstoneWormKeys {

  public static final String PREFIX = "tombstones/";

  private TombstoneWormKeys() {}

  public static String of(KeyEnvironment environment, UUID keyRef) {
    String key = PREFIX + environment.value() + "/" + keyRef;
    WormPort.requireValidKey(key);
    return key;
  }
}
