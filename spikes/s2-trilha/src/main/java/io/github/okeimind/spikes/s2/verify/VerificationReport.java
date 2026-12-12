package io.github.okeimind.spikes.s2.verify;

import java.util.List;
import java.util.Map;

/**
 * Resultado da verificação: o modo, o que ele não cobre, os problemas dos checkpoints, o resultado
 * de cada escopo e as lacunas entre os {@code genTime}, que são sinal e não reprovam.
 */
public record VerificationReport(
    Mode mode, List<Issue> checkpointIssues, Map<String, ScopeReport> scopes, List<Gap> gaps) {

  /** Modo da verificação. */
  public enum Mode {
    /** Parte da listagem da WORM e compara o banco com ela nos dois sentidos. */
    FULL,
    /** Só com o banco, para diagnóstico. */
    DATABASE_ONLY
  }

  /** Ataques que o modo não cobre. */
  public enum Limitation {
    /** Checkpoint trocado por um refeito e carimbado de novo na mesma TSA. */
    RESTAMPED_CHECKPOINT,
    /** Checkpoints apagados do fim da cadeia: os eventos deles voltam a ficar sem âncora. */
    DELETED_LAST_CHECKPOINTS
  }

  public VerificationReport {
    checkpointIssues = List.copyOf(checkpointIssues);
    scopes = Map.copyOf(scopes);
    gaps = List.copyOf(gaps);
  }

  public List<Limitation> notCovered() {
    return mode == Mode.FULL
        ? List.of()
        : List.of(Limitation.RESTAMPED_CHECKPOINT, Limitation.DELETED_LAST_CHECKPOINTS);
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
