package io.github.okeimind.audit.verify;

import io.github.okeimind.audit.AuditScope;
import io.github.okeimind.shared.Jcs;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Relatório da verificação de um ambiente. Traz só ids opacos, {@code seq}, motivos, intervalos e
 * contagens: nenhum conteúdo de evento, nenhum dado pessoal e nenhum tenant.
 *
 * @param complete falso quando o limite de tempo acabou antes do fim; o relatório incompleto não
 *     passa
 * @param checkpointFindings checkpoints que não conferem, até o teto
 * @param gaps lacunas entre os {@code genTime}, até o teto; sinal, não reprovam
 * @param retroactiveEvents eventos retroativos, até o teto; sinal, não reprovam
 * @param scopes escopos verificados, na ordem da verificação, até o teto
 */
public record VerificationReport(
    Mode mode,
    String environment,
    VerifierOptions parameters,
    boolean complete,
    List<CheckpointFinding> checkpointFindings,
    List<AnchorGap> gaps,
    List<RetroactiveEvent> retroactiveEvents,
    List<ScopeResult> scopes,
    Totals totals) {

  /** Modo da verificação. */
  public enum Mode {
    /** Só com o banco: cadeia, checkpoints, árvore, folhas e {@code genTime}, sem a WORM. */
    DATABASE_ONLY,
    /**
     * Verificação completa: o modo só com o banco mais a WORM (igualdade nos dois sentidos,
     * contiguidade das chaves, versões e modo compliance) e o carimbo guardado conferido contra as
     * âncoras do ambiente.
     */
    WITH_WORM
  }

  /** Ataques que o modo não cobre: conjunto fechado, a única lista de limites do relatório. */
  public enum Limitation {
    /** Checkpoint trocado por um refeito e carimbado de novo na mesma TSA. */
    RESTAMPED_CHECKPOINT,
    /** Últimos checkpoints apagados: os eventos que só eles cobriam voltam a ficar sem âncora. */
    DELETED_LAST_CHECKPOINTS,
    /**
     * Checkpoints refeitos com o carimbo de uma TSA com outra chave, mantidos o {@code created_at}
     * e o {@code genTime}: passam sem lacuna, porque a assinatura do carimbo não é conferida neste
     * modo.
     */
    STAMP_FROM_ANOTHER_KEY
  }

  /**
   * Contagens do ambiente inteiro, inclusive do que passou do teto das listas.
   *
   * @param checkpoints checkpoints lidos
   * @param failedCheckpoints checkpoints que não conferem e ids que faltam
   * @param scopes escopos verificados
   * @param failedScopes escopos com algum achado
   * @param gaps lacunas
   * @param retroactiveEvents eventos retroativos
   */
  public record Totals(
      long checkpoints,
      long failedCheckpoints,
      long scopes,
      long failedScopes,
      long approvedEvents,
      long unanchoredEvents,
      long failedEvents,
      long gaps,
      long retroactiveEvents) {}

  public VerificationReport {
    Objects.requireNonNull(mode, "mode");
    Objects.requireNonNull(environment, "environment");
    Objects.requireNonNull(parameters, "parameters");
    checkpointFindings = List.copyOf(checkpointFindings);
    gaps = List.copyOf(gaps);
    retroactiveEvents = List.copyOf(retroactiveEvents);
    scopes = List.copyOf(scopes);
    Objects.requireNonNull(totals, "totals");
  }

  /**
   * O que o modo só com o banco não cobre, dito no próprio relatório. A verificação completa cobre
   * os três, e a lista sai vazia.
   */
  public List<Limitation> notCovered() {
    if (mode == Mode.WITH_WORM) {
      return List.of();
    }
    return List.of(
        Limitation.RESTAMPED_CHECKPOINT,
        Limitation.DELETED_LAST_CHECKPOINTS,
        Limitation.STAMP_FROM_ANOTHER_KEY);
  }

  /**
   * Se a assinatura e a cadeia de certificados do carimbo foram validadas. No modo só com o banco,
   * não: o {@code genTime} e o resumo são lidos do token sem validar quem o assinou. Na verificação
   * completa, sim, contra as âncoras do ambiente.
   */
  public boolean stampSignatureChecked() {
    return mode == Mode.WITH_WORM;
  }

  public boolean passed() {
    return complete && totals.failedCheckpoints() == 0 && totals.failedScopes() == 0;
  }

  /** O resultado listado do escopo, se ele está entre os listados. */
  public Optional<ScopeResult> scope(AuditScope scope) {
    return scopes.stream().filter(result -> result.scope().equals(scope)).findFirst();
  }

  /** O relatório como texto JSON canônico (JCS), para entregar ao perito ou guardar. */
  public String toJson() {
    Map<String, @Nullable Object> json = new LinkedHashMap<>();
    json.put("mode", mode.name());
    json.put("environment", environment);
    json.put("complete", complete);
    json.put("passed", passed());
    if (mode == Mode.DATABASE_ONLY) {
      json.put("not_covered", notCovered().stream().map(Enum::name).toList());
    }
    json.put("stamp_signature_checked", stampSignatureChecked());
    Map<String, @Nullable Object> parametersJson = new LinkedHashMap<>();
    parametersJson.put("max_stamp_delay", parameters.maxStampDelay().toString());
    parametersJson.put("gap_limit", parameters.gapLimit().toString());
    parametersJson.put("gen_time_resolution", parameters.genTimeResolution().toString());
    parametersJson.put("clock_skew", parameters.clockSkew().toString());
    json.put("parameters", parametersJson);
    List<Object> checkpoints = new ArrayList<>();
    for (CheckpointFinding finding : checkpointFindings) {
      checkpoints.add(
          Map.of(
              "id",
              finding.checkpointId(),
              "reasons",
              finding.reasons().stream().map(Enum::name).toList()));
    }
    json.put("checkpoint_findings", checkpoints);
    List<Object> signals = new ArrayList<>();
    for (AnchorGap gap : gaps) {
      signals.add(
          Map.of(
              "code",
              AnchorGap.CODE,
              "from_checkpoint",
              gap.fromCheckpointId(),
              "to_checkpoint",
              gap.toCheckpointId(),
              "interval",
              gap.interval().toString()));
    }
    for (RetroactiveEvent event : retroactiveEvents) {
      signals.add(
          Map.of(
              "code",
              RetroactiveEvent.CODE,
              "scope",
              event.scope().opaque(),
              "seq",
              event.seq(),
              "checkpoint",
              event.checkpointId(),
              "lead",
              event.lead().toString()));
    }
    json.put("signals", signals);
    List<Object> scopeJson = new ArrayList<>();
    for (ScopeResult result : scopes) {
      Map<String, @Nullable Object> entry = new LinkedHashMap<>();
      entry.put("scope", result.scope().opaque());
      entry.put("last_seq", result.lastSeq());
      entry.put("anchored_seq", result.anchoredSeq());
      entry.put("chain_broken_from", result.chainBrokenFrom());
      entry.put("anchor_failed_through", result.anchorFailedThrough());
      entry.put("approved", result.count(EventStatus.APPROVED));
      entry.put("unanchored", result.count(EventStatus.UNANCHORED));
      entry.put("failed", result.count(EventStatus.FAILED));
      List<Object> findings = new ArrayList<>();
      for (Finding finding : result.findings()) {
        findings.add(
            Map.of(
                "seq",
                finding.seq(),
                "checkpoint",
                finding.checkpointId(),
                "reason",
                finding.reason().name()));
      }
      entry.put("findings", findings);
      entry.put("omitted_findings", result.omittedFindings());
      scopeJson.add(entry);
    }
    json.put("scopes", scopeJson);
    Map<String, @Nullable Object> totalsJson = new LinkedHashMap<>();
    totalsJson.put("checkpoints", totals.checkpoints());
    totalsJson.put("failed_checkpoints", totals.failedCheckpoints());
    totalsJson.put("scopes", totals.scopes());
    totalsJson.put("failed_scopes", totals.failedScopes());
    totalsJson.put("approved_events", totals.approvedEvents());
    totalsJson.put("unanchored_events", totals.unanchoredEvents());
    totalsJson.put("failed_events", totals.failedEvents());
    totalsJson.put("gaps", totals.gaps());
    totalsJson.put("retroactive_events", totals.retroactiveEvents());
    json.put("totals", totalsJson);
    return Jcs.canonicalString(json);
  }
}
