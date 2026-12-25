package io.github.okeimind.privacy;

import io.github.okeimind.privacy.internal.keys.SignerKeyRepository;
import io.github.okeimind.privacy.internal.keys.SignerKeyTombstoneRepository;
import io.github.okeimind.privacy.internal.keys.WormTombstones;
import io.github.okeimind.shared.ClockAnomaly;
import io.github.okeimind.shared.ControlRuns;
import io.github.okeimind.shared.LastSuccessGauge;
import io.github.okeimind.shared.WormPort;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.time.Clock;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Verificador de destruição, sem tenant. Cobra:
 *
 * <ol>
 *   <li>nenhum {@code key_ref} com lápide em qualquer fonte existe em {@code signer_key} ({@code
 *       destroyed_key_present});
 *   <li>as três fontes têm o mesmo conjunto de {@code key_ref}, com o mesmo motivo, e o instante do
 *       principal e do {@code tombstone_log} é igual ao da WORM ({@code
 *       key_destruction_incomplete});
 *   <li>por uma {@link Check} extra, que soma achados sem mudar os outros itens: a lápide e o
 *       evento da trilha um para um ({@code key_destruction_incomplete}); repetir a destruição não
 *       corrige esse item, e os achados dele vão para investigação;
 *   <li>cada chave de {@code tombstones/} tem uma única versão ({@code anchor_extra_version}).
 * </ol>
 *
 * <p>Os itens 1 e 2 se corrigem repetindo a destruição a partir de qualquer fonte; o item 4 não se
 * corrige e vai para investigação. A saída é o relatório, a métrica {@value #FINDINGS_METRIC} por
 * alerta e uma linha de log por alerta, só com o nome e a contagem: nenhum {@code key_ref} em
 * rótulo de métrica nem no log.
 *
 * <p>{@link #verify} só confere, e serve também a quem pede a verificação fora do agendamento. Quem
 * conclui o controle é a tarefa agendada, que chama {@link #concluded} depois de uma execução que
 * terminou, com ou sem achado: o instante dela sai em {@value #LAST_SUCCESS_METRIC}. Um operador
 * que rode a verificação à mão não esconde assim um agendador parado. Antes da primeira conclusão
 * conhecida a série não existe.
 */
public final class DestructionVerifier {

  public static final String FINDINGS_METRIC = "okei.privacy.destruction.verifier.findings";
  public static final String RUNS_METRIC = "okei.privacy.destruction.verifier.runs";
  public static final String LAST_SUCCESS_METRIC = "okei.privacy.destruction.verifier.last.success";

  private static final Logger LOG = LoggerFactory.getLogger(DestructionVerifier.class);

  /** Alertas do verificador. */
  public enum Alert {
    DESTROYED_KEY_PRESENT("destroyed_key_present", true),
    KEY_DESTRUCTION_INCOMPLETE("key_destruction_incomplete", true),
    ANCHOR_EXTRA_VERSION("anchor_extra_version", false);

    private final String value;
    private final boolean correctable;

    Alert(String value, boolean correctable) {
      this.value = value;
      this.correctable = correctable;
    }

    public String value() {
      return value;
    }

    /** Se repetir a destruição corrige; o contrário vai para investigação. */
    public boolean correctable() {
      return correctable;
    }
  }

  /**
   * Cobrança extra, com as lápides do principal; soma achados ao relatório. Quando repetir a
   * destruição não corrige o que ela acha, {@link #correctable()} é falso, e os achados dela vão
   * também à lista de investigação do relatório e a uma linha de log própria, com {@code
   * correctable=false}, mesmo num alerta que se corrige nos outros itens.
   */
  @FunctionalInterface
  public interface Check {
    Map<Alert, Set<UUID>> findings(Map<UUID, Tombstone> mainTombstones);

    /** Se repetir a destruição corrige os achados desta cobrança. */
    default boolean correctable() {
      return true;
    }
  }

  /**
   * Achados por alerta, todos os alertas presentes e vazios quando passam, e, por alerta, os {@code
   * key_ref} que repetir a destruição não corrige e vão para investigação.
   */
  public record Report(Map<Alert, Set<UUID>> findings, Map<Alert, Set<UUID>> investigate) {

    public Report(Map<Alert, Set<UUID>> findings) {
      this(findings, Map.of());
    }

    public boolean passed() {
      return findings.values().stream().allMatch(Set::isEmpty);
    }

    public Set<UUID> of(Alert alert) {
      return findings.getOrDefault(alert, Set.of());
    }

    /** Achados do alerta que repetir a destruição não corrige. */
    public Set<UUID> toInvestigate(Alert alert) {
      return investigate.getOrDefault(alert, Set.of());
    }
  }

  private final SignerKeyRepository keystore;
  private final SignerKeyTombstoneRepository mainTombstones;
  private final WormTombstones worm;
  private final List<Check> extraChecks;
  private final LastSuccessGauge lastSuccess;
  private final ClockAnomaly clockAnomaly;
  private final Map<Alert, AtomicInteger> gauges = new EnumMap<>(Alert.class);
  private final Counter passedRuns;
  private final Counter failedRuns;

  public DestructionVerifier(
      SignerKeyRepository keystore,
      SignerKeyTombstoneRepository mainTombstones,
      WormPort worm,
      MeterRegistry registry,
      Clock clock,
      List<Check> extraChecks) {
    this.keystore = keystore;
    this.mainTombstones = mainTombstones;
    this.worm = new WormTombstones(worm);
    this.extraChecks = List.copyOf(extraChecks);
    this.clockAnomaly = new ClockAnomaly(registry, "destruction_verifier");
    this.lastSuccess =
        new LastSuccessGauge(
            registry,
            clock,
            LAST_SUCCESS_METRIC,
            "Instante da última verificação de destruição concluída, em segundos desde a época",
            Tags.empty());
    for (Alert alert : Alert.values()) {
      gauges.put(
          alert,
          Objects.requireNonNull(
              registry.gauge(
                  FINDINGS_METRIC,
                  List.of(io.micrometer.core.instrument.Tag.of("alert", alert.value())),
                  new AtomicInteger())));
    }
    this.passedRuns = registry.counter(RUNS_METRIC, "result", "passed");
    this.failedRuns = registry.counter(RUNS_METRIC, "result", "failed");
  }

  /** Lê as três fontes e o keystore e cobra os itens. */
  public Report verify() {
    Map<UUID, WormTombstones.Stored> wormStored = worm.all();
    Map<UUID, Tombstone> main = mainTombstones.all();
    Map<UUID, Tombstone> log = keystore.tombstoneLog();

    Set<UUID> all = new TreeSet<>();
    all.addAll(wormStored.keySet());
    all.addAll(main.keySet());
    all.addAll(log.keySet());

    Map<Alert, Set<UUID>> findings = new EnumMap<>(Alert.class);
    for (Alert alert : Alert.values()) {
      findings.put(alert, new TreeSet<>());
    }
    findings.get(Alert.DESTROYED_KEY_PRESENT).addAll(keystore.presentKeys(all).keySet());
    for (UUID keyRef : all) {
      Optional<Tombstone> inWorm =
          Optional.ofNullable(wormStored.get(keyRef)).flatMap(WormTombstones.Stored::tombstone);
      Tombstone inMain = main.get(keyRef);
      Tombstone inLog = log.get(keyRef);
      if (inWorm.isEmpty()
          || inMain == null
          || inLog == null
          || !inWorm.get().equals(inMain)
          || !inWorm.get().equals(inLog)) {
        findings.get(Alert.KEY_DESTRUCTION_INCOMPLETE).add(keyRef);
      }
    }
    wormStored.forEach((keyRef, stored) -> {
      if (stored.versions() > 1) {
        findings.get(Alert.ANCHOR_EXTRA_VERSION).add(keyRef);
      }
    });
    Map<Alert, Set<UUID>> investigate = new EnumMap<>(Alert.class);
    for (Alert alert : Alert.values()) {
      investigate.put(alert, new TreeSet<>());
    }
    for (Check check : extraChecks) {
      check
          .findings(main)
          .forEach((alert, keyRefs) -> {
            findings.get(alert).addAll(keyRefs);
            if (!check.correctable()) {
              investigate.get(alert).addAll(keyRefs);
            }
          });
    }

    Report report = new Report(findings, investigate);
    publish(report);
    return report;
  }

  /** O controle agendado concluiu neste instante. */
  public void concluded(Instant at) {
    if (lastSuccess.ahead()) {
      clockAnomaly.record();
    }
    lastSuccess.concluded(at);
  }

  /**
   * A última conclusão do controle, achada no banco na subida. O tempo decorrido é o que o banco
   * calculou, e um instante no futuro dele conta como anomalia e não é publicado.
   */
  public void restored(ControlRuns.Conclusion last) {
    if (ClockAnomaly.ahead(last.elapsed())) {
      clockAnomaly.record();
    } else {
      lastSuccess.restoredIfUnknown(last.at(), last.elapsed());
    }
  }

  private void publish(Report report) {
    for (Alert alert : Alert.values()) {
      int count = report.of(alert).size();
      gauges.get(alert).set(count);
      int toInvestigate = report.toInvestigate(alert).size();
      int correctable = alert.correctable() ? count - toInvestigate : 0;
      if (count > 0) {
        if (correctable > 0 || !alert.correctable()) {
          LOG.atError()
              .addKeyValue("alert", alert.value())
              .addKeyValue("count", alert.correctable() ? correctable : count)
              .addKeyValue("correctable", alert.correctable())
              .log(
                  "key destruction verifier alert {} count={}",
                  alert.value(),
                  alert.correctable() ? correctable : count);
        }
        if (alert.correctable() && toInvestigate > 0) {
          LOG.atError()
              .addKeyValue("alert", alert.value())
              .addKeyValue("count", toInvestigate)
              .addKeyValue("correctable", false)
              .log(
                  "key destruction verifier alert {} count={} to investigate",
                  alert.value(),
                  toInvestigate);
        }
      } else {
        LOG.atInfo()
            .addKeyValue("alert", alert.value())
            .addKeyValue("count", 0)
            .log("key destruction verifier check {} passed", alert.value());
      }
    }
    (report.passed() ? passedRuns : failedRuns).increment();
  }

  @Override
  public String toString() {
    return "DestructionVerifier";
  }
}
