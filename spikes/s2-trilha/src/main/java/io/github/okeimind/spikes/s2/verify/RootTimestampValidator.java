package io.github.okeimind.spikes.s2.verify;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * Valida o carimbo de um checkpoint (os 32 bytes do {@code checkpoint_hash}) contra o TrustStore.
 */
@FunctionalInterface
public interface RootTimestampValidator {

  TimestampCheck check(byte[] token, byte[] stampedData);

  /**
   * Resultado da validação.
   *
   * @param genTime {@code genTime} lido do token, quando o token é legível
   * @param detail motivo da reprovação, ou {@code "ok"}
   */
  record TimestampCheck(boolean valid, @Nullable Instant genTime, String detail) {}
}
