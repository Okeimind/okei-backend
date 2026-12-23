package io.github.okeimind.audit.verify;

import io.github.okeimind.audit.AuditScope;
import java.sql.Connection;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Verificação da trilha de um ambiente no modo só com o banco. Primeiro a cadeia de checkpoints do
 * ambiente; depois cada escopo da união dos escopos pedidos com os escopos das folhas, com a cadeia
 * recalculada e as folhas conferidas contra ela. O relatório diz o que este modo não cobre.
 *
 * <p>Não é bean do Spring e não abre conexão: lê pela conexão que o chamador entrega, que precisa
 * estar numa transação somente leitura em {@code REPEATABLE READ} ou {@code SERIALIZABLE}, para ler
 * um instantâneo só do começo ao fim. A conexão administrativa de uma ferramenta de operação ou de
 * perícia vê todos os escopos; o contexto de uma conta, pela RLS, só os dela, e nenhum papel de
 * runtime lê as tabelas da âncora (para esse caso, {@link ChainVerifier}).
 *
 * <p>Log: uma linha por checkpoint e por escopo reprovados, até o teto do relatório, e uma linha de
 * resumo, só com ambiente, id do checkpoint, tipo do escopo, {@code seq}, motivos e contagens. O id
 * do escopo fica só no relatório: nos escopos de conta e de organização, ele é o id da conta ou da
 * organização.
 */
public final class AuditVerifier {

  private static final Logger LOG = LoggerFactory.getLogger(AuditVerifier.class);

  static final Set<String> ENVIRONMENTS = Set.of("production", "sandbox");

  private final TrailSource source;
  private final VerifierOptions options;
  private final Clock clock;
  private final boolean compareAnchoredHeads;

  public AuditVerifier(TrailSource source, VerifierOptions options, Clock clock) {
    this(source, options, clock, true);
  }

  private AuditVerifier(
      TrailSource source, VerifierOptions options, Clock clock, boolean compareAnchoredHeads) {
    this.source = Objects.requireNonNull(source, "source");
    this.options = Objects.requireNonNull(options, "options");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.compareAnchoredHeads = compareAnchoredHeads;
  }

  /**
   * Verificador sobre a conexão dada, que precisa estar numa transação somente leitura em {@code
   * REPEATABLE READ} ou {@code SERIALIZABLE}, com o autocommit desligado.
   *
   * @throws AuditVerificationException com {@code CONNECTION_NOT_READ_ONLY} ou {@code
   *     CONNECTION_WITHOUT_SNAPSHOT} quando não está
   */
  public static AuditVerifier over(Connection connection, VerifierOptions options, Clock clock) {
    return new AuditVerifier(JdbcTrailSource.readOnly(connection, options), options, clock);
  }

  /**
   * Cópia sem a comparação entre a cabeça recalculada e a folha. Existe só para o controle negativo
   * dos testes, que mostra as reescritas consistentes passando sem ela.
   */
  AuditVerifier withoutAnchoredHeadComparison() {
    return new AuditVerifier(source, options, clock, false);
  }

  public VerificationReport verify(String environment, ScopeSelection selection) {
    return verify(environment, selection, ScopeListener.NONE);
  }

  /** Verifica o ambiente e entrega cada escopo ao {@code listener}, inclusive os fora do teto. */
  public VerificationReport verify(
      String environment, ScopeSelection selection, ScopeListener listener) {
    return verify(environment, selection, listener, null);
  }

  /**
   * Verificação completa: as conferências deste modo com os motivos achados fora do banco (a
   * comparação com a WORM e o carimbo conferido contra as âncoras), montados por quem chama. O
   * relatório sai no modo {@code WITH_WORM}, sem {@code notCovered} e com {@code
   * stamp_signature_checked} verdadeiro; quem chama responde por ter conferido todos os
   * checkpoints.
   */
  public VerificationReport verify(
      String environment, ScopeSelection selection, CheckpointEvidence evidence) {
    return verify(
        environment, selection, ScopeListener.NONE, Objects.requireNonNull(evidence, "evidence"));
  }

  private VerificationReport verify(
      String environment,
      ScopeSelection selection,
      ScopeListener listener,
      @Nullable CheckpointEvidence evidence) {
    requireEnvironment(environment);
    Objects.requireNonNull(selection, "selection");
    Objects.requireNonNull(listener, "listener");
    VerificationReport.Mode mode =
        evidence == null
            ? VerificationReport.Mode.DATABASE_ONLY
            : VerificationReport.Mode.WITH_WORM;
    Deadline deadline = new Deadline(clock, options);
    CheckpointVerifier.Outcome checkpoints =
        new CheckpointVerifier(source, options, evidence).verify(environment, deadline);
    for (CheckpointFinding finding : checkpoints.findings()) {
      LOG.warn(
          "audit verify checkpoint failed: environment={} id={} reasons={}",
          environment,
          finding.checkpointId(),
          finding.reasons());
    }
    ScopeWalker walker = new ScopeWalker(source, options, compareAnchoredHeads);
    List<ScopeResult> listed = new ArrayList<>();
    List<RetroactiveEvent> retroactive = new ArrayList<>();
    long scopes = 0;
    long failedScopes = 0;
    long approved = 0;
    long unanchored = 0;
    long failedEvents = 0;
    long retroactiveCount = 0;
    boolean complete = checkpoints.complete();
    ScopeUnion union = new ScopeUnion(environment, selection);
    for (AuditScope scope = complete ? union.next() : null; scope != null; scope = union.next()) {
      if (deadline.expired()) {
        complete = false;
        break;
      }
      ScopeWalker.Walk walk = walker.walk(environment, scope, checkpoints, deadline);
      if (!walk.complete()) {
        complete = false;
        break;
      }
      ScopeResult result = walk.toScopeResult();
      listener.onScope(result);
      scopes++;
      approved += result.count(EventStatus.APPROVED);
      unanchored += result.count(EventStatus.UNANCHORED);
      failedEvents += result.count(EventStatus.FAILED);
      if (!result.passed()) {
        failedScopes++;
        if (failedScopes <= options.maxListedFindings()) {
          Finding first = result.firstInvalid().orElseThrow();
          LOG.warn(
              "audit verify scope failed: environment={} scope_type={} seq={} reason={} findings={}",
              environment,
              scope.type().value(),
              first.seq(),
              first.reason(),
              result.findings().size() + result.omittedFindings());
        }
      }
      if (listed.size() < options.maxListedFindings()) {
        listed.add(result);
      }
      retroactiveCount += walk.retroactiveCount();
      for (RetroactiveEvent event : walk.retroactive()) {
        if (retroactive.size() < options.maxListedFindings()) {
          retroactive.add(event);
        }
      }
    }
    VerificationReport report =
        new VerificationReport(
            mode,
            environment,
            options,
            complete,
            checkpoints.findings(),
            checkpoints.gaps(),
            retroactive,
            listed,
            new VerificationReport.Totals(
                checkpoints.checkpointCount(),
                checkpoints.failedCount(),
                scopes,
                failedScopes,
                approved,
                unanchored,
                failedEvents,
                checkpoints.gapCount(),
                retroactiveCount));
    LOG.info(
        "audit verify finished: environment={} mode={} complete={} passed={} checkpoints={}"
            + " failed_checkpoints={} scopes={} failed_scopes={} approved={} unanchored={}"
            + " failed={} gaps={} retroactive={}",
        environment,
        report.mode(),
        complete,
        report.passed(),
        checkpoints.checkpointCount(),
        checkpoints.failedCount(),
        scopes,
        failedScopes,
        approved,
        unanchored,
        failedEvents,
        checkpoints.gapCount(),
        retroactiveCount);
    return report;
  }

  static void requireEnvironment(String environment) {
    Objects.requireNonNull(environment, "environment");
    if (!ENVIRONMENTS.contains(environment)) {
      throw new AuditVerificationException(
          AuditVerificationException.Failure.UNKNOWN_ENVIRONMENT, null);
    }
  }

  /**
   * União, em ordem de escopo opaco e sem repetir, dos escopos pedidos com os das folhas. Em {@link
   * ScopeSelection#all()}, os pedidos são os escopos com cabeça e os escopos com eventos. Cada
   * fonte é lida em páginas.
   */
  private final class ScopeUnion {

    private final List<Stream> streams = new ArrayList<>();
    private @Nullable AuditScope last;

    ScopeUnion(String environment, ScopeSelection selection) {
      if (selection.isAll()) {
        streams.add(new Stream(environment, source::headScopes));
        streams.add(new Stream(environment, source::eventScopes));
      } else {
        streams.add(new Stream(selection.scopes()));
      }
      streams.add(new Stream(environment, source::leafScopes));
    }

    @Nullable AuditScope next() {
      AuditScope smallest = null;
      for (Stream stream : streams) {
        AuditScope head = stream.peekAfter(last);
        if (head != null
            && (smallest == null || ScopeSelection.ORDER.compare(head, smallest) < 0)) {
          smallest = head;
        }
      }
      last = smallest;
      return smallest;
    }
  }

  /** Página de escopos de uma fonte. */
  @FunctionalInterface
  private interface ScopePage {
    List<AuditScope> read(String environment, @Nullable AuditScope after, int limit);
  }

  /** Uma fonte de escopos em ordem, lida em páginas sob demanda. */
  private final class Stream {

    private final @Nullable String environment;
    private final @Nullable ScopePage pages;
    private final List<AuditScope> buffer = new ArrayList<>();
    private int position;
    private boolean exhausted;

    Stream(String environment, ScopePage pages) {
      this.environment = environment;
      this.pages = pages;
    }

    Stream(List<AuditScope> fixed) {
      this.environment = null;
      this.pages = null;
      this.buffer.addAll(fixed);
      this.exhausted = true;
    }

    /** O primeiro escopo da fonte maior que {@code after}. */
    @Nullable AuditScope peekAfter(@Nullable AuditScope after) {
      while (true) {
        while (position < buffer.size()) {
          AuditScope candidate = buffer.get(position);
          if (after == null || ScopeSelection.ORDER.compare(candidate, after) > 0) {
            return candidate;
          }
          position++;
        }
        if (exhausted || pages == null || environment == null) {
          return null;
        }
        AuditScope from = buffer.isEmpty() ? null : buffer.getLast();
        List<AuditScope> page = pages.read(environment, from, options.pageSize());
        buffer.clear();
        position = 0;
        buffer.addAll(page);
        if (page.size() < options.pageSize()) {
          exhausted = true;
        }
      }
    }
  }
}
