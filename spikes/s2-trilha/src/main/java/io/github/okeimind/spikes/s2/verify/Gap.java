package io.github.okeimind.spikes.s2.verify;

import java.time.Duration;

/**
 * Lacuna ({@code anchor_gap}): intervalo entre os {@code genTime} de dois checkpoints consecutivos
 * acima do limite. Entra no relatório sem reprovar, porque uma queda da TSA, da WORM ou do job
 * produz a mesma lacuna.
 */
public record Gap(long fromCheckpointId, long toCheckpointId, Duration interval) {

  public static final String CODE = "anchor_gap";
}
