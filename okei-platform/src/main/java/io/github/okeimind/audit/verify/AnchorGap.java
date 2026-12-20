package io.github.okeimind.audit.verify;

import java.time.Duration;
import java.util.Objects;

/**
 * Lacuna ({@code anchor_gap}): intervalo entre os {@code genTime} de dois checkpoints consecutivos
 * acima do {@code gapLimit}. É sinal e não reprova sozinha, porque a queda da TSA, da WORM ou do
 * worker produz a mesma lacuna.
 */
public record AnchorGap(long fromCheckpointId, long toCheckpointId, Duration interval) {

  /** Código do sinal. */
  public static final String CODE = "anchor_gap";

  public AnchorGap {
    Objects.requireNonNull(interval, "interval");
  }
}
