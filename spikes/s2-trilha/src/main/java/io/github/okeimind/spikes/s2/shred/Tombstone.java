package io.github.okeimind.spikes.s2.shred;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

/**
 * Lápide da chave de um signatário: só o {@code key_ref} opaco, o instante da destruição e o
 * motivo. Nenhum dado pessoal. O instante fica em milissegundos, como no banco.
 */
public record Tombstone(UUID keyRef, Instant destroyedAt, Reason reason) {

  public Tombstone {
    Objects.requireNonNull(keyRef, "keyRef");
    Objects.requireNonNull(reason, "reason");
    destroyedAt = destroyedAt.truncatedTo(ChronoUnit.MILLIS);
  }

  /** Motivo da destruição: expurgo pela retenção ou eliminação aceita do titular. */
  public enum Reason {
    PURGE("purge"),
    DATA_SUBJECT("data_subject");

    private final String code;

    Reason(String code) {
      this.code = code;
    }

    public String code() {
      return code;
    }

    public static Reason ofCode(String code) {
      for (Reason reason : values()) {
        if (reason.code.equals(code)) {
          return reason;
        }
      }
      throw new IllegalArgumentException("unknown tombstone reason");
    }
  }
}
