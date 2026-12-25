package io.github.okeimind.audit.anchor;

import io.github.okeimind.shared.ControlRuns;
import io.github.okeimind.shared.ControlRuns.Control;
import io.github.okeimind.shared.WormCompliance;
import io.github.okeimind.shared.WormException;
import io.github.okeimind.shared.WormPort;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Conferência diária de um ambiente contra a WORM, sem tenant e sem chamar a TSA:
 *
 * <ul>
 *   <li>lista as versões de todas as chaves de {@code checkpoints/{ambiente}/}: chave com mais de
 *       uma versão gera {@code anchor_extra_version}, e versão fora do modo compliance gera {@code
 *       anchor_divergence} com o motivo {@code worm_not_compliant};
 *   <li>compara com a versão mais antiga da chave cada checkpoint gravado no banco desde a
 *       conferência anterior: linha diferente do objeto, ou sem chave, gera {@code
 *       anchor_divergence} e grava a parada do ambiente ({@code checkpoint_differs} ou {@code
 *       database_ahead}); a retenção de cada versão desses checkpoints vai até pelo menos o {@code
 *       created_at} mais o prazo configurado;
 *   <li>intervalo acima do limite da lacuna entre os {@code genTime} de checkpoints consecutivos
 *       gera {@code anchor_gap}.
 * </ul>
 *
 * <p>"Desde a conferência anterior" sai da marca, guardada em memória por instância e por ambiente:
 * o último id conferido sem divergência de conteúdo, antes do primeiro id que divergiu. A primeira
 * conferência depois da subida compara todos os checkpoints do ambiente. Enquanto a divergência
 * existir, a marca não passa dela, e cada conferência relê os ids seguintes e repete o alerta; a
 * parada não é gravada de novo enquanto houver uma igual sem reconhecimento. A versão extra e a
 * versão fora do modo compliance não seguram a marca: elas não têm parada nem reconhecimento.
 *
 * <p>Cada leitura do banco é uma transação curta; nenhuma fica aberta durante a WORM. A conferência
 * que chega ao fim grava a conclusão do ambiente ({@link ControlRuns}), depois da última chamada à
 * WORM; a que não chega não grava nada.
 */
public final class AnchorConference {

  private static final Logger LOG = LoggerFactory.getLogger(AnchorConference.class);

  /** Motivo do log e do relatório para a versão fora do modo compliance. */
  static final String NOT_COMPLIANT = "worm_not_compliant";

  /** Resultado da conferência de um ambiente. */
  public enum Outcome {
    /** Conferência feita, com ou sem alerta. */
    CONFERRED,
    /** A WORM não respondeu; nada conferido, e a marca da conferência anterior fica. */
    WORM_UNAVAILABLE
  }

  /** Alerta emitido pela conferência. */
  public record Alert(AnchorAlert alert, long checkpointId, String reason) {}

  /**
   * O que a conferência de um ambiente fez.
   *
   * @param conferredThrough id da marca do ambiente, ou 0 sem marca
   */
  public record Result(
      String environment, Outcome outcome, List<Alert> alerts, long conferredThrough) {

    public Result {
      alerts = List.copyOf(alerts);
    }
  }

  /** Último checkpoint do ambiente conferido sem divergência de conteúdo. */
  private record Mark(long id, Instant genTime) {}

  private final AnchorStore store;
  private final CheckpointWorm worm;
  private final WormCompliance compliance;
  private final Duration gapLimit;
  private final Clock clock;
  private final AnchorMetrics metrics;
  private final ControlRuns runs;
  private final Map<String, Mark> marks = new ConcurrentHashMap<>();

  AnchorConference(
      AnchorStore store,
      WormPort worm,
      WormCompliance compliance,
      Duration gapLimit,
      Clock clock,
      AnchorMetrics metrics,
      ControlRuns runs) {
    this.store = Objects.requireNonNull(store, "store");
    this.worm = new CheckpointWorm(worm);
    this.compliance = Objects.requireNonNull(compliance, "compliance");
    this.gapLimit = Objects.requireNonNull(gapLimit, "gapLimit");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.metrics = Objects.requireNonNull(metrics, "metrics");
    this.runs = Objects.requireNonNull(runs, "runs");
  }

  /** Confere o ambiente ({@code production} ou {@code sandbox}). */
  public Result run(String environment) {
    CheckpointWorm.prefix(environment);
    List<Alert> alerts = new ArrayList<>();
    Set<Long> notCompliant = new HashSet<>();
    @Nullable Mark previous = marks.get(environment);
    long through = previous == null ? 0 : previous.id();
    try {
      versions(environment, alerts, notCompliant);
      Mark mark = compareSince(environment, previous, alerts, notCompliant);
      if (mark != null) {
        marks.put(environment, mark);
        through = mark.id();
      }
    } catch (WormException e) {
      LOG.warn(
          "anchor conference: environment={} outcome={} conferred_through={}",
          environment,
          Outcome.WORM_UNAVAILABLE,
          through);
      return new Result(environment, Outcome.WORM_UNAVAILABLE, alerts, through);
    }
    LOG.info(
        "anchor conference: environment={} outcome={} conferred_through={} alerts={}",
        environment,
        Outcome.CONFERRED,
        through,
        alerts.size());
    metrics.conferred(environment, runs.concluded(Control.ANCHOR_CONFERENCE, environment));
    return new Result(environment, Outcome.CONFERRED, alerts, through);
  }

  /** Versões de todas as chaves do ambiente e o modo de cada uma. */
  private void versions(String environment, List<Alert> alerts, Set<Long> notCompliant) {
    for (long id : worm.keys(environment).ids()) {
      List<String> versions = worm.versions(environment, id);
      if (versions.size() > 1) {
        alert(environment, alerts, AnchorAlert.EXTRA_VERSION, id, HaltReason.EXTRA_VERSION.value());
      }
      for (String version : versions) {
        if (!compliance.modeCompliant(worm.retention(environment, id, version))) {
          alert(environment, alerts, AnchorAlert.DIVERGENCE, id, NOT_COMPLIANT);
          notCompliant.add(id);
          break;
        }
      }
    }
  }

  /**
   * Compara com a WORM os checkpoints gravados depois da marca e confere a lacuna entre eles. Todos
   * entram na conta da lacuna; a marca devolvida para antes do primeiro com divergência de
   * conteúdo.
   */
  private @Nullable Mark compareSince(
      String environment, @Nullable Mark previous, List<Alert> alerts, Set<Long> notCompliant) {
    Mark last = previous;
    Mark mark = previous;
    boolean diverged = false;
    for (long id : store.checkpointIdsAfter(environment, previous == null ? 0 : previous.id())) {
      Optional<StoredCheckpoint> found = store.checkpoint(environment, id);
      if (found.isEmpty()) {
        continue;
      }
      StoredCheckpoint row = found.get();
      List<String> versions = worm.versions(environment, id);
      if (versions.isEmpty()) {
        diverge(environment, alerts, id, HaltReason.DATABASE_AHEAD);
        diverged = true;
      } else {
        String oldest = versions.getFirst();
        Optional<byte[]> content = worm.read(environment, id, oldest);
        boolean same =
            content.isPresent()
                && CheckpointObject.matches(
                    row, CheckpointWorm.key(environment, id), oldest, content.get());
        if (!same) {
          diverge(environment, alerts, id, HaltReason.CHECKPOINT_DIFFERS);
          diverged = true;
        }
        for (String version : notCompliant.contains(id) ? List.<String>of() : versions) {
          if (!compliance.versionCompliant(
              worm.retention(environment, id, version), row.header().createdAt())) {
            alert(environment, alerts, AnchorAlert.DIVERGENCE, id, NOT_COMPLIANT);
            break;
          }
        }
      }
      if (last != null
          && Duration.between(last.genTime(), row.tsaGenTime()).compareTo(gapLimit) > 0) {
        alert(environment, alerts, AnchorAlert.GAP, id, "none");
      }
      last = new Mark(id, row.tsaGenTime());
      if (!diverged) {
        mark = last;
      }
    }
    return mark;
  }

  /**
   * Divergência de conteúdo: alerta sempre, e parada do ambiente, em transação curta, se não houver
   * uma igual sem reconhecimento.
   */
  private void diverge(String environment, List<Alert> alerts, long id, HaltReason reason) {
    store.haltUnlessPending(
        environment, reason, id, clock.instant().truncatedTo(ChronoUnit.MICROS));
    metrics.halted(environment, true);
    alert(environment, alerts, AnchorAlert.DIVERGENCE, id, reason.value());
  }

  private void alert(
      String environment, List<Alert> alerts, AnchorAlert alert, long id, String reason) {
    metrics.alert(environment, alert, id, reason);
    alerts.add(new Alert(alert, id, reason));
  }
}
