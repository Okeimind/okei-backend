package io.github.okeimind.audit.anchor;

import io.github.okeimind.audit.verify.AnchorLeaf;
import io.github.okeimind.audit.verify.CheckpointHeader;
import io.github.okeimind.shared.TimestampEnvironment;
import io.github.okeimind.shared.TimestampException;
import io.github.okeimind.shared.TimestampPort;
import io.github.okeimind.shared.TimestampResult;
import io.github.okeimind.shared.TimestampUnavailableException;
import io.github.okeimind.shared.WormException;
import io.github.okeimind.shared.WormObjectExistsException;
import io.github.okeimind.shared.WormPort;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Uma rodada do checkpoint de um ambiente, nesta ordem:
 *
 * <ol>
 *   <li>lê a WORM: a última chave de {@code checkpoints/{ambiente}/} e as versões dela. Com a WORM
 *       fora do ar, a rodada termina aqui e nenhum carimbo é pedido;
 *   <li>lê do banco, em transação curta, as paradas sem reconhecimento e o último checkpoint. Com
 *       parada, a rodada reemite o alerta, repete a conferência das folhas do checkpoint regravado
 *       e termina sem gravar;
 *   <li>compara o último do banco com a última chave da WORM ({@link #reconcile}): segue, regrava a
 *       partir da WORM ou para com {@code anchor_divergence} ou {@code anchor_extra_version},
 *       gravando a parada;
 *   <li>lê as cabeças que avançaram ({@code list_advanced_heads}) e decide pelo relógio: com cabeça
 *       que avançou, grava no máximo um checkpoint a cada {@link #BATCH_INTERVAL}, contado do
 *       {@code created_at} do último; sem cabeça que avançou, grava o batimento quando o último tem
 *       {@link #HEARTBEAT} ou mais; sem checkpoint anterior, não há batimento;
 *   <li>monta a árvore, o cabeçalho e o {@code checkpoint_hash}, com o {@code created_at} lido do
 *       {@link Clock} antes do carimbo;
 *   <li>pede o carimbo do SHA-256 dos 32 bytes do {@code checkpoint_hash} à TSA do ambiente;
 *   <li>grava o objeto na WORM só se a chave não existir;
 *   <li>grava a linha e as folhas no banco, em transação curta.
 * </ol>
 *
 * <p>Nenhuma transação do banco fica aberta, nem conexão reservada, durante o carimbo e a escrita
 * na WORM. A unicidade do id vem da escrita condicional da WORM: a rodada que perde a disputa pelo
 * id não grava nada e a seguinte lê o anterior da WORM.
 *
 * <p>Diante da WORM ({@link #reconcile}):
 *
 * <ul>
 *   <li>último do banco igual à última chave: segue;
 *   <li>falta no banco só o último da WORM, e o anterior confere: regrava a linha e as folhas a
 *       partir do objeto, emite {@code anchor_restored_from_worm} e confere cada folha contra o
 *       hash gravado do evento no {@code seq} dela, na mesma transação; conferindo, segue para o
 *       checkpoint seguinte, e senão grava a parada no mesmo {@code COMMIT} e para;
 *   <li>cauda de dois ou mais checkpoints faltando no banco, último do banco diferente do objeto da
 *       mesma chave, banco à frente da WORM ou objeto fora do formato: grava a parada e para;
 *   <li>chave com mais de uma versão: grava a parada e para com {@code anchor_extra_version}.
 * </ul>
 *
 * <p>A conferência das folhas depois de regravar é um sinal barato e parcial: ela compara o hash
 * gravado do evento, não recalcula a cadeia. Quem decide é a verificação completa.
 */
public final class Checkpointer {

  /** Intervalo mínimo entre checkpoints de um ambiente quando alguma cabeça avançou. */
  public static final Duration BATCH_INTERVAL = Duration.ofMinutes(5);

  /** Idade do último checkpoint que dispara o batimento, sem cabeça que avançou. */
  public static final Duration HEARTBEAT = Duration.ofHours(1);

  private static final Logger LOG = LoggerFactory.getLogger(Checkpointer.class);

  /** O que a rodada fez. */
  public enum Outcome {
    /** Gravou um checkpoint novo. */
    WRITTEN,
    /** Nada a gravar: nenhuma cabeça avançou e não é hora do batimento, ou antes dos 5 minutos. */
    IDLE,
    /** Parada persistente: nada gravado. */
    HALTED,
    /** A WORM não respondeu; nenhum carimbo foi pedido ou nada foi gravado. */
    WORM_UNAVAILABLE,
    /** A TSA não respondeu; nada gravado, e a rodada seguinte tenta de novo com o mesmo id. */
    STAMP_UNAVAILABLE,
    /** A TSA recusou ou o carimbo não conferiu; nada gravado, sem repetir na rodada. */
    STAMP_REFUSED,
    /** Outra rodada gravou antes a chave do mesmo id; nada gravado. */
    KEY_TAKEN
  }

  /** Passo registrado pela rodada, na ordem em que aconteceu. */
  public sealed interface Step permits Restored, Written, Alerted {}

  /** Checkpoint regravado no banco a partir da WORM. */
  public record Restored(long checkpointId) implements Step {}

  /** Checkpoint gravado na WORM e no banco. */
  public record Written(long checkpointId) implements Step {}

  /** Alerta emitido. */
  public record Alerted(AnchorAlert alert, long checkpointId, @Nullable HaltReason reason)
      implements Step {}

  /**
   * Resultado da rodada.
   *
   * @param steps restauração, gravação e alertas, na ordem
   * @param written checkpoint gravado, quando {@link Outcome#WRITTEN}
   * @param restored checkpoint regravado a partir da WORM, quando houve
   * @param haltReason motivo da parada, quando {@link Outcome#HALTED}
   */
  public record Round(
      String environment,
      Outcome outcome,
      List<Step> steps,
      @Nullable StoredCheckpoint written,
      @Nullable StoredCheckpoint restored,
      @Nullable HaltReason haltReason) {

    public Round {
      steps = List.copyOf(steps);
    }
  }

  /** Pontos de queda dos testes: depois do carimbo e depois da escrita na WORM. */
  record Hooks(Runnable afterStamp, Runnable afterWormWrite) {
    static final Hooks NONE = new Hooks(() -> {}, () -> {});
  }

  private final AnchorStore store;
  private final CheckpointWorm worm;
  private final TimestampPort timestamps;
  private final Clock clock;
  private final AnchorMetrics metrics;
  private final Hooks hooks;

  Checkpointer(
      AnchorStore store,
      WormPort worm,
      TimestampPort timestamps,
      Clock clock,
      AnchorMetrics metrics,
      Hooks hooks) {
    this.store = Objects.requireNonNull(store, "store");
    this.worm = new CheckpointWorm(worm);
    this.timestamps = Objects.requireNonNull(timestamps, "timestamps");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.metrics = Objects.requireNonNull(metrics, "metrics");
    this.hooks = Objects.requireNonNull(hooks, "hooks");
  }

  /**
   * Publica, na subida, o instante do último checkpoint de cada ambiente, pelo {@code created_at}
   * do banco. Com o banco fora do ar, a série fica ausente até a primeira rodada que o ler.
   */
  void publishLastCheckpoints() {
    try {
      for (String environment : CheckpointWorm.ENVIRONMENTS) {
        store.read(environment).last().ifPresent(last -> publishFound(environment, last));
      }
    } catch (RuntimeException e) {
      // Só a classe: a mensagem pode trazer detalhe do banco
      LOG.warn("anchor last checkpoint not read at startup: failure={}", e.getClass().getName());
    }
  }

  /**
   * O checkpoint achado conta com o {@code created_at} dele. Um instante no futuro não é publicado:
   * até ele passar, nenhum outro checkpoint é devido, e a âncora parada pareceria recente.
   */
  private void publishFound(String environment, StoredCheckpoint found) {
    Instant createdAt = found.header().createdAt();
    if (!createdAt.isAfter(clock.instant())) {
      metrics.checkpointed(environment, createdAt);
    }
  }

  /** Uma rodada do ambiente ({@code production} ou {@code sandbox}). */
  public Round run(String environment) {
    CheckpointWorm.prefix(environment);
    RoundLog log = new RoundLog(environment);

    WormView view;
    try {
      view = readWorm(environment);
    } catch (WormException e) {
      return log.finish(Outcome.WORM_UNAVAILABLE);
    }

    AnchorStore.State state = store.read(environment);
    if (!state.halts().isEmpty()) {
      return halted(log, state.halts());
    }

    Reconciliation reconciliation;
    try {
      reconciliation = reconcile(environment, view, state.last(), log);
    } catch (WormException e) {
      return log.finish(Outcome.WORM_UNAVAILABLE);
    }
    if (reconciliation.halt() != null) {
      return log.finish(Outcome.HALTED);
    }
    metrics.halted(environment, false);
    Optional<StoredCheckpoint> last = reconciliation.last();
    // Já conferido com a WORM: pode ser de outra instância, ou regravado depois de uma queda
    last.ifPresent(stored -> publishFound(environment, stored));

    List<AnchorLeaf> heads = store.advancedHeads(environment);
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    if (!due(heads.isEmpty(), last.map(c -> c.header().createdAt()).orElse(null), now)) {
      return log.finish(Outcome.IDLE);
    }

    StoredCheckpoint unstamped = build(environment, heads, last.orElse(null), now);
    TimestampResult stamp;
    long stampStart = System.nanoTime();
    try {
      stamp =
          timestamps.timestamp(
              timestampEnvironment(environment),
              "SHA-256",
              sha256(HexFormat.of().parseHex(unstamped.checkpointHash())));
    } catch (TimestampUnavailableException e) {
      log.stampMillis = millisSince(stampStart);
      return log.finish(Outcome.STAMP_UNAVAILABLE, unstamped.id());
    } catch (TimestampException e) {
      log.stampMillis = millisSince(stampStart);
      LOG.error(
          "anchor stamp refused: environment={} checkpoint_id={} failure={}",
          environment,
          unstamped.id(),
          e.getClass().getName());
      return log.finish(Outcome.STAMP_REFUSED, unstamped.id());
    }
    log.stampMillis = millisSince(stampStart);
    hooks.afterStamp().run();

    StoredCheckpoint stamped =
        new StoredCheckpoint(
            unstamped.header(),
            unstamped.checkpointHash(),
            stamp.token(),
            stamp.genTime(),
            unstamped.leaves(),
            CheckpointWorm.key(environment, unstamped.id()),
            "pending");
    String versionId;
    long wormStart = System.nanoTime();
    try {
      versionId = worm.putIfAbsent(environment, stamped.id(), CheckpointObject.encode(stamped));
    } catch (WormObjectExistsException e) {
      log.wormMillis = millisSince(wormStart);
      return log.finish(Outcome.KEY_TAKEN, stamped.id());
    } catch (WormException e) {
      log.wormMillis = millisSince(wormStart);
      return log.finish(Outcome.WORM_UNAVAILABLE, stamped.id());
    }
    log.wormMillis = millisSince(wormStart);
    hooks.afterWormWrite().run();

    StoredCheckpoint written = stamped.withWorm(stamped.wormKey(), versionId);
    store.insert(environment, written);
    log.steps.add(new Written(written.id()));
    log.written = written;
    metrics.checkpointed(environment, clock.instant());
    return log.finish(Outcome.WRITTEN, written.id());
  }

  /** O checkpoint é devido agora, pelas regras do agrupamento de 5 minutos e do batimento. */
  static boolean due(boolean noAdvancedHead, @Nullable Instant lastCreatedAt, Instant now) {
    if (lastCreatedAt == null) {
      return !noAdvancedHead;
    }
    Duration wait = noAdvancedHead ? HEARTBEAT : BATCH_INTERVAL;
    return !now.isBefore(lastCreatedAt.plus(wait));
  }

  /**
   * Árvore, provas, cabeçalho e {@code checkpoint_hash} do próximo checkpoint, ainda sem carimbo.
   */
  static StoredCheckpoint build(
      String environment,
      List<AnchorLeaf> heads,
      @Nullable StoredCheckpoint previous,
      Instant createdAt) {
    List<AnchorLeaf> sorted = AnchorLeaf.sorted(heads);
    List<byte[]> leafHashes = new ArrayList<>(sorted.size());
    for (AnchorLeaf leaf : sorted) {
      leafHashes.add(leaf.hash());
    }
    HexFormat hex = HexFormat.of();
    MerkleProofs.Tree tree = MerkleProofs.of(leafHashes);
    List<StoredCheckpoint.StoredLeaf> leaves = new ArrayList<>(sorted.size());
    for (int index = 0; index < sorted.size(); index++) {
      List<String> proof = new ArrayList<>();
      for (byte[] sibling : tree.proofs().get(index)) {
        proof.add(hex.formatHex(sibling));
      }
      leaves.add(new StoredCheckpoint.StoredLeaf(index, sorted.get(index), proof));
    }
    CheckpointHeader header =
        new CheckpointHeader(
            environment,
            previous == null ? 1 : previous.id() + 1,
            createdAt,
            sorted.size(),
            hex.formatHex(tree.root()),
            previous == null ? null : previous.checkpointHash());
    return new StoredCheckpoint(
        header, header.hash(), new byte[0], createdAt, leaves, "pending", "pending");
  }

  // Leitura da WORM

  /** O que a WORM tem no fim do prefixo do ambiente. */
  private sealed interface WormView {}

  private record EmptyWorm() implements WormView {}

  /** A última chave, as versões dela e o conteúdo da mais antiga. */
  private record LastObject(long id, List<String> versions, byte[] oldest) implements WormView {}

  /** Chave fora do formato no prefixo, ou objeto ilegível na última chave. */
  private record InvalidWorm(long checkpointId) implements WormView {}

  private WormView readWorm(String environment) {
    CheckpointWorm.Listing listing = worm.last(environment);
    OptionalLong lastId = listing.lastId();
    if (listing.invalidKey()) {
      return new InvalidWorm(lastId.orElse(1));
    }
    if (lastId.isEmpty()) {
      return new EmptyWorm();
    }
    long id = lastId.getAsLong();
    List<String> versions = worm.versions(environment, id);
    if (versions.isEmpty()) {
      return new InvalidWorm(id);
    }
    Optional<byte[]> oldest = worm.read(environment, id, versions.getFirst());
    if (oldest.isEmpty()) {
      return new InvalidWorm(id);
    }
    return new LastObject(id, versions, oldest.get());
  }

  // Comparação com a WORM

  private record Reconciliation(Optional<StoredCheckpoint> last, @Nullable HaltReason halt) {}

  private Reconciliation reconcile(
      String environment, WormView view, Optional<StoredCheckpoint> last, RoundLog log) {
    long dbLast = last.map(StoredCheckpoint::id).orElse(0L);
    switch (view) {
      case InvalidWorm invalid -> {
        return stop(log, HaltReason.WORM_OBJECT_INVALID, Math.max(invalid.checkpointId(), 1));
      }
      case EmptyWorm empty -> {
        if (dbLast > 0) {
          return stop(log, HaltReason.DATABASE_AHEAD, dbLast);
        }
        return new Reconciliation(last, null);
      }
      case LastObject object -> {
        long wormLast = object.id();
        if (object.versions().size() > 1) {
          return stop(log, HaltReason.EXTRA_VERSION, wormLast);
        }
        if (dbLast > wormLast) {
          return stop(log, HaltReason.DATABASE_AHEAD, dbLast);
        }
        if (dbLast == wormLast) {
          boolean same =
              CheckpointObject.matches(
                  last.orElseThrow(),
                  CheckpointWorm.key(environment, wormLast),
                  object.versions().getFirst(),
                  object.oldest());
          return same
              ? new Reconciliation(last, null)
              : stop(log, HaltReason.CHECKPOINT_DIFFERS, wormLast);
        }
        if (dbLast < wormLast - 1) {
          return stop(log, HaltReason.CHECKPOINTS_MISSING, wormLast);
        }
        return restore(environment, object, last, log);
      }
    }
  }

  /** Falta no banco só o último da WORM: confere o anterior, regrava e confere as folhas. */
  private Reconciliation restore(
      String environment, LastObject object, Optional<StoredCheckpoint> last, RoundLog log) {
    StoredCheckpoint fromWorm;
    try {
      fromWorm =
          CheckpointObject.decode(
              object.oldest(),
              environment,
              object.id(),
              CheckpointWorm.key(environment, object.id()),
              object.versions().getFirst());
    } catch (CheckpointObject.InvalidObjectException e) {
      return stop(log, HaltReason.WORM_OBJECT_INVALID, object.id());
    }
    if (last.isPresent()) {
      StoredCheckpoint previous = last.get();
      List<String> versions = worm.versions(environment, previous.id());
      if (versions.size() > 1) {
        return stop(log, HaltReason.EXTRA_VERSION, previous.id());
      }
      Optional<byte[]> content =
          versions.isEmpty()
              ? Optional.empty()
              : worm.read(environment, previous.id(), versions.getFirst());
      boolean previousMatches =
          content.isPresent()
              && CheckpointObject.matches(
                  previous,
                  CheckpointWorm.key(environment, previous.id()),
                  versions.getFirst(),
                  content.get())
              && previous.checkpointHash().equals(fromWorm.header().prevCheckpointHash());
      if (!previousMatches) {
        return stop(log, HaltReason.CHECKPOINT_DIFFERS, object.id());
      }
    }
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    boolean leavesMatch = store.restore(environment, fromWorm, now);
    log.restored = fromWorm;
    log.steps.add(new Restored(fromWorm.id()));
    alert(log, AnchorAlert.RESTORED_FROM_WORM, fromWorm.id(), null);
    if (!leavesMatch) {
      // A parada já foi gravada no mesmo COMMIT da regravação
      log.haltReason = HaltReason.RESTORED_LEAF_MISMATCH;
      alert(log, AnchorAlert.DIVERGENCE, fromWorm.id(), HaltReason.RESTORED_LEAF_MISMATCH);
      metrics.halted(environment, true);
      return new Reconciliation(Optional.of(fromWorm), HaltReason.RESTORED_LEAF_MISMATCH);
    }
    return new Reconciliation(Optional.of(fromWorm), null);
  }

  private Reconciliation stop(RoundLog log, HaltReason reason, long checkpointId) {
    store.halt(
        log.environment, reason, checkpointId, clock.instant().truncatedTo(ChronoUnit.MICROS));
    log.haltReason = reason;
    alert(log, reason.alert(), checkpointId, reason);
    metrics.halted(log.environment, true);
    return new Reconciliation(Optional.empty(), reason);
  }

  // Parada persistente

  /**
   * Rodada com parada sem reconhecimento: reemite o alerta de cada parada e repete a conferência
   * das folhas do checkpoint regravado da WORM, sem gravar nada.
   */
  private Round halted(RoundLog log, List<AnchorStore.Halt> halts) {
    for (AnchorStore.Halt halt : halts) {
      alert(log, halt.reason().alert(), halt.checkpointId(), halt.reason());
      if (halt.reason() == HaltReason.RESTORED_LEAF_MISMATCH) {
        Optional<StoredCheckpoint> restored =
            store.checkpoint(log.environment, halt.checkpointId());
        String leaves = "missing";
        if (restored.isPresent()) {
          List<AnchorLeaf> anchored =
              restored.get().leaves().stream().map(StoredCheckpoint.StoredLeaf::leaf).toList();
          List<@Nullable String> hashes = store.eventHashes(log.environment, anchored);
          boolean match = true;
          for (int i = 0; i < anchored.size(); i++) {
            match &= anchored.get(i).headHash().equals(hashes.get(i));
          }
          leaves = match ? "match" : "mismatch";
        }
        LOG.warn(
            "anchor halt recheck: environment={} checkpoint_id={} leaves={}",
            log.environment,
            halt.checkpointId(),
            leaves);
      }
    }
    log.haltReason = halts.getFirst().reason();
    metrics.halted(log.environment, true);
    return log.finish(Outcome.HALTED);
  }

  private void alert(
      RoundLog log, AnchorAlert alert, long checkpointId, @Nullable HaltReason reason) {
    metrics.alert(log.environment, alert, checkpointId, reason);
    log.steps.add(new Alerted(alert, checkpointId, reason));
  }

  private static TimestampEnvironment timestampEnvironment(String environment) {
    return environment.equals(TimestampEnvironment.PRODUCTION.value())
        ? TimestampEnvironment.PRODUCTION
        : TimestampEnvironment.SANDBOX;
  }

  /** SHA-256 dos bytes: o resumo que a TSA carimba é o dos 32 bytes do {@code checkpoint_hash}. */
  static byte[] sha256(byte[] data) {
    try {
      return java.security.MessageDigest.getInstance("SHA-256").digest(data);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }

  private static long millisSince(long start) {
    return (System.nanoTime() - start) / 1_000_000;
  }

  /** Passos e durações da rodada, e a linha de log do fim dela. */
  private static final class RoundLog {

    final String environment;
    final List<Step> steps = new ArrayList<>();
    @Nullable StoredCheckpoint written;
    @Nullable StoredCheckpoint restored;
    @Nullable HaltReason haltReason;
    long stampMillis = -1;
    long wormMillis = -1;

    RoundLog(String environment) {
      this.environment = environment;
    }

    Round finish(Outcome outcome) {
      return finish(outcome, 0);
    }

    Round finish(Outcome outcome, long checkpointId) {
      String line =
          "anchor round: environment={} outcome={} checkpoint_id={} stamp_ms={} worm_ms={}";
      if (outcome == Outcome.WRITTEN || outcome == Outcome.IDLE) {
        LOG.info(line, environment, outcome, checkpointId, stampMillis, wormMillis);
      } else {
        LOG.warn(line, environment, outcome, checkpointId, stampMillis, wormMillis);
      }
      return new Round(environment, outcome, steps, written, restored, haltReason);
    }
  }
}
