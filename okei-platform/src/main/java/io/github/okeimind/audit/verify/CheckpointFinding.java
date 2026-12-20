package io.github.okeimind.audit.verify;

import java.util.List;
import java.util.Objects;

/** Checkpoint que não confere, com os motivos, na ordem em que foram achados. */
public record CheckpointFinding(long checkpointId, List<Reason> reasons) {

  public CheckpointFinding {
    Objects.requireNonNull(reasons, "reasons");
    reasons = List.copyOf(reasons);
  }
}
