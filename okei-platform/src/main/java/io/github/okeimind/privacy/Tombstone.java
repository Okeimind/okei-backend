package io.github.okeimind.privacy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

/**
 * Lápide de uma chave destruída: o {@code key_ref} opaco, o instante e o motivo, sem dado pessoal.
 * O instante é truncado em milissegundos, a precisão do objeto da WORM, para sair igual nas três
 * fontes.
 */
public record Tombstone(UUID keyRef, Instant destroyedAt, DestructionReason reason) {

  public Tombstone {
    Objects.requireNonNull(keyRef, "keyRef");
    Objects.requireNonNull(reason, "reason");
    destroyedAt = destroyedAt.truncatedTo(ChronoUnit.MILLIS);
  }
}
