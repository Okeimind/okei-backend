package io.github.okeimind.audit.verify;

import io.github.okeimind.audit.AuditScope;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Resultado da verificação só da cadeia de um escopo, sem checkpoints: a que roda com o contexto de
 * uma conta, sem acesso às tabelas da âncora. Não diz se um evento está ancorado.
 *
 * @param lastSeq maior {@code seq} lido; {@code 0} sem eventos
 * @param chainBrokenFrom primeiro {@code seq} em que a cadeia quebra; {@code 0} com a cadeia
 *     íntegra
 * @param complete falso quando o limite de tempo acabou antes do fim do escopo
 */
public record ChainResult(
    AuditScope scope,
    long lastSeq,
    long chainBrokenFrom,
    List<Finding> findings,
    int omittedFindings,
    boolean complete) {

  public ChainResult {
    Objects.requireNonNull(scope, "scope");
    findings = List.copyOf(findings);
  }

  public boolean passed() {
    return complete && findings.isEmpty() && omittedFindings == 0;
  }

  public Optional<Finding> firstInvalid() {
    return findings.stream().min(Comparator.comparingLong(Finding::seq));
  }

  /** Último {@code seq} com a cadeia íntegra até ele. */
  public long intactThrough() {
    return chainBrokenFrom > 0 ? chainBrokenFrom - 1 : lastSeq;
  }
}
