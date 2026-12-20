package io.github.okeimind.audit.verify;

import java.util.Objects;

/**
 * Achado num escopo: o {@code seq}, o motivo e, quando vem de uma folha ou de um checkpoint, o id
 * do checkpoint ({@code 0} quando não se aplica).
 */
public record Finding(long seq, long checkpointId, Reason reason) {

  public Finding {
    Objects.requireNonNull(reason, "reason");
  }
}
