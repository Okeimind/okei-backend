package io.github.okeimind.spikes.s2.verify;

import java.util.List;

/**
 * Resultado da verificação de um escopo.
 *
 * @param lastSeq maior {@code seq} gravado
 * @param anchoredSeq maior {@code seq} coberto por um checkpoint; {@code 0} sem checkpoint
 */
public record ScopeReport(String scope, long lastSeq, long anchoredSeq, List<Issue> issues) {

  public ScopeReport {
    issues = List.copyOf(issues);
  }

  public boolean passed() {
    return issues.isEmpty();
  }

  /** O primeiro evento apontado como inválido, ou {@code 0}. */
  public long firstInvalidSeq() {
    return issues.stream().mapToLong(Issue::seq).filter(s -> s > 0).min().orElse(0);
  }

  public EventStatus statusOf(long seq) {
    for (Issue issue : issues) {
      boolean chainBrokenBefore = issue.kind().isChain() && issue.seq() <= seq;
      boolean anchorFailedAfter = !issue.kind().isChain() && issue.seq() >= seq;
      if (chainBrokenBefore || anchorFailedAfter) {
        return EventStatus.FAILED;
      }
    }
    return seq <= anchoredSeq ? EventStatus.VERIFIED : EventStatus.UNANCHORED;
  }
}
