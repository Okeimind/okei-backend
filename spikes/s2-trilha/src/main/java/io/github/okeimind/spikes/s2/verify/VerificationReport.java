package io.github.okeimind.spikes.s2.verify;

import java.util.List;
import java.util.Map;

/** Resultado da verificação: problemas dos checkpoints e o resultado de cada escopo. */
public record VerificationReport(List<Issue> checkpointIssues, Map<String, ScopeReport> scopes) {

  public VerificationReport {
    checkpointIssues = List.copyOf(checkpointIssues);
    scopes = Map.copyOf(scopes);
  }

  public boolean passed() {
    return checkpointIssues.isEmpty() && scopes.values().stream().allMatch(ScopeReport::passed);
  }

  public ScopeReport scope(String scope) {
    ScopeReport report = scopes.get(scope);
    if (report == null) {
      throw new IllegalArgumentException("scope not verified");
    }
    return report;
  }
}
