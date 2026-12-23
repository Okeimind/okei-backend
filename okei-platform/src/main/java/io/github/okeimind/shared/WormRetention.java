package io.github.okeimind.shared;

import java.time.Instant;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Retenção de uma versão de objeto da WORM, como o provedor reporta.
 *
 * @param mode modo de bloqueio da versão
 * @param retainUntil fim da retenção; nulo sem bloqueio ou no modo simulado
 */
public record WormRetention(WormLockMode mode, @Nullable Instant retainUntil) {

  public WormRetention {
    Objects.requireNonNull(mode, "mode");
  }
}
