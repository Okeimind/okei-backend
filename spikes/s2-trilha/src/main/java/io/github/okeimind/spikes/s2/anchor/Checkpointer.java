package io.github.okeimind.spikes.s2.anchor;

import io.github.okeimind.spikes.s2.worm.WormViolationException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import org.jspecify.annotations.Nullable;

/**
 * Job do checkpoint encadeado: confere o último checkpoint do banco com a última chave da WORM, lê
 * as cabeças que avançaram, monta a árvore de Merkle e o cabeçalho, pede o carimbo do {@code
 * checkpoint_hash}, grava o objeto na WORM, só se a chave não existir, e depois a linha no banco.
 *
 * <p>Diante da WORM, antes de montar o checkpoint N:
 *
 * <ul>
 *   <li>último do banco igual à última chave da WORM: segue;
 *   <li>o banco não tem só o último da WORM, e o anterior confere (queda entre a WORM e o banco, ou
 *       o último checkpoint apagado do banco): grava a linha a partir do objeto da WORM, registra
 *       {@link Signal#ANCHOR_RESTORED_FROM_WORM} e confere cada folha restaurada contra o hash
 *       gravado do evento no {@code seq} da folha; se alguma não confere, registra {@link
 *       Signal#ANCHOR_DIVERGENCE} e não grava o checkpoint seguinte;
 *   <li>qualquer outra diferença: não grava checkpoint e registra {@link Signal#ANCHOR_DIVERGENCE}.
 * </ul>
 *
 * <p>Sem cabeça que avançou, grava um checkpoint de batimento, com zero folhas, quando o último
 * checkpoint tem {@link #HEARTBEAT} ou mais pelo relógio injetado; antes disso, não grava nada.
 *
 * <p>Roda com o papel {@code app_worker}, sem contexto de tenant: a leitura das cabeças e dos
 * hashes dos eventos passa pelas funções {@code list_advanced_heads()} e {@code
 * event_hash_at(scope, seq)}. A conexão é do checkpointer, que abre e fecha as próprias transações.
 * Uma trava consultiva serializa checkpointers concorrentes; o carimbo e a gravação na WORM
 * acontecem com a transação aberta, como na parte 1. As folhas são ordenadas pelo escopo ({@link
 * String#compareTo}).
 */
public final class Checkpointer {

  /** Chave da trava consultiva do checkpoint. */
  static final long LOCK_KEY = 0x5332_414e_4348_4f52L;

  /** Intervalo do batimento: sem cabeça que avançou, um checkpoint vazio a cada hora. */
  public static final Duration HEARTBEAT = Duration.ofHours(1);

  /** Casos registrados pela rodada, com os nomes da arquitetura. */
  public enum Signal {
    ANCHOR_RESTORED_FROM_WORM("anchor_restored_from_worm"),
    ANCHOR_DIVERGENCE("anchor_divergence");

    private final String code;

    Signal(String code) {
      this.code = code;
    }

    public String code() {
      return code;
    }
  }

  /** O que a rodada fez. */
  public enum Outcome {
    /** Gravou um checkpoint novo. */
    WRITTEN,
    /** Nenhuma cabeça avançou e o último checkpoint tem menos de uma hora. */
    IDLE,
    /** Parou sem gravar checkpoint novo. */
    DIVERGENCE
  }

  /** Motivo da divergência. */
  public enum Divergence {
    /** O banco tem checkpoint que a WORM não tem. */
    DATABASE_AHEAD_OF_WORM,
    /** O último checkpoint do banco é diferente do objeto da mesma chave na WORM. */
    LAST_CHECKPOINT_DIFFERS,
    /** Falta no banco só o último da WORM, mas o anterior não confere. */
    PREVIOUS_CHECKPOINT_DIFFERS,
    /** Faltam no banco dois ou mais checkpoints do fim da WORM. */
    CHECKPOINTS_MISSING_IN_DATABASE,
    /** O checkpoint regravado da WORM tem folha que não confere com o hash gravado do evento. */
    RESTORED_LEAVES_DO_NOT_MATCH_EVENTS,
    /** A escrita condicional recusou o id: a chave já está na WORM. */
    WORM_KEY_TAKEN
  }

  /**
   * Resultado da rodada.
   *
   * @param signals casos registrados, na ordem em que aconteceram
   * @param written checkpoint gravado, quando {@link Outcome#WRITTEN}
   * @param restored checkpoint regravado a partir da WORM, quando houve
   * @param divergence motivo, quando {@link Outcome#DIVERGENCE}
   */
  public record Run(
      Outcome outcome,
      List<Signal> signals,
      @Nullable Checkpoint written,
      @Nullable Checkpoint restored,
      @Nullable Divergence divergence) {

    public Run {
      signals = List.copyOf(signals);
    }
  }

  private final RootStamper stamper;
  private final Clock clock;
  private final @Nullable CheckpointWorm worm;
  private final Runnable afterWormWrite;

  public Checkpointer(RootStamper stamper, Clock clock, CheckpointWorm worm) {
    this(stamper, clock, Objects.requireNonNull(worm, "worm"), () -> {});
  }

  /**
   * @param afterWormWrite chamado depois de gravar o objeto na WORM e antes da linha no banco; os
   *     testes simulam por ele uma queda entre os dois
   */
  Checkpointer(
      RootStamper stamper, Clock clock, @Nullable CheckpointWorm worm, Runnable afterWormWrite) {
    this.stamper = Objects.requireNonNull(stamper, "stamper");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.worm = worm;
    this.afterWormWrite = Objects.requireNonNull(afterWormWrite, "afterWormWrite");
  }

  /**
   * Checkpointer só com o banco, como na parte 1, com o encadeamento e o batimento: não lê nem
   * grava a WORM. Serve só aos controles dos testes, que mostram o que a WORM impede.
   */
  public static Checkpointer withoutWorm(RootStamper stamper, Clock clock) {
    return new Checkpointer(stamper, clock, null, () -> {});
  }

  /** Uma rodada do job. */
  public Run run(Connection worker) throws SQLException {
    worker.setAutoCommit(false);
    List<Signal> signals = new ArrayList<>();
    @Nullable Checkpoint restored = null;
    try {
      lock(worker);
      Optional<Checkpoint> last = CheckpointStore.readLast(worker);
      if (worm != null) {
        Reconciliation reconciliation = reconcile(worker, worm, last, signals);
        restored = reconciliation.restored();
        if (reconciliation.divergence() != null) {
          // A linha regravada da WORM fica, com o registro da restauração
          worker.commit();
          signals.add(Signal.ANCHOR_DIVERGENCE);
          return new Run(Outcome.DIVERGENCE, signals, null, restored, reconciliation.divergence());
        }
        if (restored != null) {
          worker.commit();
          lock(worker);
          last = CheckpointStore.readLast(worker);
          if (last.isEmpty() || last.get().id() != restored.id()) {
            worker.rollback();
            signals.add(Signal.ANCHOR_DIVERGENCE);
            return new Run(
                Outcome.DIVERGENCE, signals, null, restored, Divergence.DATABASE_AHEAD_OF_WORM);
          }
        }
      }

      List<AnchorLeaf> heads = advancedHeads(worker);
      Instant now = clock.instant();
      boolean heartbeatDue =
          last.isPresent() && !now.isBefore(last.get().createdAt().plus(HEARTBEAT));
      if (heads.isEmpty() && !heartbeatDue) {
        worker.rollback();
        return new Run(Outcome.IDLE, signals, null, restored, null);
      }
      Checkpoint checkpoint = build(heads, last.orElse(null), now);
      if (worm != null) {
        String versionId;
        try {
          versionId = worm.putIfAbsent(checkpoint);
        } catch (WormViolationException e) {
          worker.rollback();
          signals.add(Signal.ANCHOR_DIVERGENCE);
          return new Run(Outcome.DIVERGENCE, signals, null, restored, Divergence.WORM_KEY_TAKEN);
        }
        afterWormWrite.run();
        checkpoint = withWorm(checkpoint, worm.key(checkpoint.id()), versionId);
      }
      CheckpointStore.insert(worker, checkpoint);
      worker.commit();
      return new Run(Outcome.WRITTEN, signals, checkpoint, restored, null);
    } catch (SQLException | RuntimeException e) {
      worker.rollback();
      throw e;
    }
  }

  private record Reconciliation(@Nullable Checkpoint restored, @Nullable Divergence divergence) {}

  private static Reconciliation reconcile(
      Connection worker, CheckpointWorm worm, Optional<Checkpoint> last, List<Signal> signals)
      throws SQLException {
    OptionalLong wormLastId = worm.lastId();
    long wormLast = wormLastId.orElse(0);
    long dbLast = last.map(Checkpoint::id).orElse(0L);
    if (dbLast > wormLast) {
      return new Reconciliation(null, Divergence.DATABASE_AHEAD_OF_WORM);
    }
    if (dbLast == wormLast) {
      boolean same = last.isEmpty() || matchesWorm(worm, last.get());
      return new Reconciliation(null, same ? null : Divergence.LAST_CHECKPOINT_DIFFERS);
    }
    if (dbLast < wormLast - 1) {
      return new Reconciliation(null, Divergence.CHECKPOINTS_MISSING_IN_DATABASE);
    }
    // Falta só o último da WORM: queda entre a WORM e o banco, ou o último apagado do banco
    Checkpoint fromWorm = worm.oldest(wormLast);
    boolean previousMatches =
        last.isEmpty()
            ? fromWorm.prevCheckpointHash() == null
            : matchesWorm(worm, last.get())
                && last.get().checkpointHash().equals(fromWorm.prevCheckpointHash());
    if (!previousMatches || fromWorm.id() != wormLast) {
      return new Reconciliation(null, Divergence.PREVIOUS_CHECKPOINT_DIFFERS);
    }
    CheckpointStore.insert(worker, fromWorm);
    signals.add(Signal.ANCHOR_RESTORED_FROM_WORM);
    if (!leavesMatchEvents(worker, fromWorm)) {
      return new Reconciliation(fromWorm, Divergence.RESTORED_LEAVES_DO_NOT_MATCH_EVENTS);
    }
    return new Reconciliation(fromWorm, null);
  }

  private static boolean matchesWorm(CheckpointWorm worm, Checkpoint row) {
    List<CheckpointWorm.StoredVersion> versions = worm.versions(row.id());
    return !versions.isEmpty() && worm.matches(row, row.id(), versions.getFirst());
  }

  /** Cada folha confere com o hash gravado do evento no {@code seq} da folha, no escopo dela. */
  private static boolean leavesMatchEvents(Connection worker, Checkpoint checkpoint)
      throws SQLException {
    try (PreparedStatement statement = worker.prepareStatement("SELECT event_hash_at(?, ?)")) {
      for (Checkpoint.StoredLeaf stored : checkpoint.leaves()) {
        statement.setString(1, stored.leaf().scope());
        statement.setLong(2, stored.leaf().seq());
        try (ResultSet result = statement.executeQuery()) {
          result.next();
          if (!stored.leaf().headHash().equals(result.getString(1))) {
            return false;
          }
        }
      }
    }
    return true;
  }

  private Checkpoint build(List<AnchorLeaf> heads, @Nullable Checkpoint previous, Instant now) {
    List<AnchorLeaf> sorted = new ArrayList<>(heads);
    sorted.sort(Comparator.comparing(AnchorLeaf::scope));
    List<byte[]> leafHashes = sorted.stream().map(AnchorLeaf::hash).toList();
    String rootHex = HexFormat.of().formatHex(Merkle.root(leafHashes));
    Instant createdAt = now.truncatedTo(ChronoUnit.MICROS);
    long id = previous == null ? 1 : previous.id() + 1;
    String prevHash = previous == null ? null : previous.checkpointHash();
    String checkpointHash =
        Checkpoint.hashOf(Checkpoint.header(id, createdAt, prevHash, rootHex, sorted.size()));

    byte[] token = stamper.stamp(HexFormat.of().parseHex(checkpointHash));
    Instant genTime = TimestampTokens.generationTime(token);

    List<Checkpoint.StoredLeaf> stored = new ArrayList<>();
    for (int index = 0; index < sorted.size(); index++) {
      List<String> proof =
          Merkle.inclusionProof(leafHashes, index).stream().map(HexFormat.of()::formatHex).toList();
      stored.add(new Checkpoint.StoredLeaf(index, sorted.get(index), proof));
    }
    return new Checkpoint(
        id,
        createdAt,
        prevHash,
        rootHex,
        sorted.size(),
        checkpointHash,
        token,
        genTime,
        stored,
        null,
        null);
  }

  private static Checkpoint withWorm(Checkpoint c, String key, String versionId) {
    return new Checkpoint(
        c.id(),
        c.createdAt(),
        c.prevCheckpointHash(),
        c.merkleRoot(),
        c.leafCount(),
        c.checkpointHash(),
        c.tsaToken(),
        c.tsaGenTime(),
        c.leaves(),
        key,
        versionId);
  }

  private static void lock(Connection worker) throws SQLException {
    try (PreparedStatement lock = worker.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
      lock.setLong(1, LOCK_KEY);
      lock.execute();
    }
  }

  private static List<AnchorLeaf> advancedHeads(Connection worker) throws SQLException {
    List<AnchorLeaf> heads = new ArrayList<>();
    try (Statement statement = worker.createStatement();
        ResultSet result =
            statement.executeQuery("SELECT scope, seq, hash FROM list_advanced_heads()")) {
      while (result.next()) {
        heads.add(new AnchorLeaf(result.getString(1), result.getLong(2), result.getString(3)));
      }
    }
    return heads;
  }
}
