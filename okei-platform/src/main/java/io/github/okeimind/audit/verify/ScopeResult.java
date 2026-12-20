package io.github.okeimind.audit.verify;

import io.github.okeimind.audit.AuditScope;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Resultado de um escopo. A situação de cada evento sai de quatro números, sem guardar evento por
 * evento: a cadeia quebrada vale do {@code seq} da quebra em diante; a folha que não confere
 * reprova os eventos até ela; a folha que confere aprova os eventos até ela; o resto é sem âncora.
 *
 * @param lastSeq maior {@code seq} lido do escopo; {@code 0} sem eventos
 * @param anchoredSeq maior {@code seq} de folha que confere; {@code 0} sem folha
 * @param chainBrokenFrom primeiro {@code seq} em que a cadeia quebra; {@code 0} com a cadeia
 *     íntegra
 * @param anchorFailedThrough maior {@code seq} de folha que não confere; {@code 0} sem nenhuma
 * @param findings achados em ordem de leitura, até o teto do relatório
 * @param omittedFindings achados além do teto
 */
public record ScopeResult(
    AuditScope scope,
    long lastSeq,
    long anchoredSeq,
    long chainBrokenFrom,
    long anchorFailedThrough,
    List<Finding> findings,
    int omittedFindings) {

  public ScopeResult {
    Objects.requireNonNull(scope, "scope");
    findings = List.copyOf(findings);
  }

  public boolean passed() {
    return findings.isEmpty() && omittedFindings == 0;
  }

  /** O primeiro registro inválido: o achado de menor {@code seq}. */
  public Optional<Finding> firstInvalid() {
    return findings.stream().min(Comparator.comparingLong(Finding::seq));
  }

  /** Posições de evento descritas: de 1 até o maior {@code seq} lido ou reprovado por folha. */
  public long positions() {
    return Math.max(lastSeq, anchorFailedThrough);
  }

  public EventStatus statusOf(long seq) {
    if (seq < 1 || seq > positions()) {
      throw new IllegalArgumentException("seq outside the verified scope");
    }
    boolean chainBroken = chainBrokenFrom > 0 && seq >= chainBrokenFrom;
    if (chainBroken || seq <= anchorFailedThrough) {
      return EventStatus.FAILED;
    }
    return seq <= anchoredSeq ? EventStatus.APPROVED : EventStatus.UNANCHORED;
  }

  /** Quantos eventos do escopo estão na situação dada. */
  public long count(EventStatus status) {
    long total = positions();
    long brokenFrom = chainBrokenFrom > 0 ? chainBrokenFrom : total + 1;
    // Reprovados: [1, anchorFailedThrough] mais [brokenFrom, total], sem contar duas vezes
    long failed =
        Math.min(anchorFailedThrough, total)
            + Math.max(0, total - Math.max(brokenFrom - 1, anchorFailedThrough));
    long approved =
        Math.max(0, Math.min(anchoredSeq, Math.min(total, brokenFrom - 1)) - anchorFailedThrough);
    return switch (status) {
      case FAILED -> failed;
      case APPROVED -> approved;
      case UNANCHORED -> total - failed - approved;
    };
  }
}
