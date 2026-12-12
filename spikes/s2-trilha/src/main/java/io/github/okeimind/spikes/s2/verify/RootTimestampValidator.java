package io.github.okeimind.spikes.s2.verify;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** Valida o carimbo de uma raiz de checkpoint contra o TrustStore. */
@FunctionalInterface
public interface RootTimestampValidator {

  TimestampCheck check(byte[] token, byte[] root);

  /**
   * Resultado da validação.
   *
   * @param genTime {@code genTime} lido do token, quando o token é legível
   * @param detail motivo da reprovação, ou {@code "ok"}
   */
  record TimestampCheck(boolean valid, @Nullable Instant genTime, String detail) {}
}
