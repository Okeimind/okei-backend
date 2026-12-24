package io.github.okeimind.api.internal.ratelimit;

import io.github.okeimind.api.internal.ratelimit.StoreResult.Batch;
import io.github.okeimind.api.internal.ratelimit.StoreResult.FailureClass;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/**
 * Um comando ao banco em voo por chave de balde nesta instância. A primeira requisição de uma chave
 * sem comando em voo leva o comando; as que chegam com ele em voo esperam juntas, até a capacidade
 * do balde, e o comando seguinte decide o grupo inteiro de uma vez. A que seria a capacidade mais
 * um do grupo recebe {@link StoreResult.QueueFull} na hora, sem SQL.
 *
 * <p>Quem espera no grupo espera na própria thread, sem vaga do executor e sem conexão. Só o
 * comando em voo ocupa uma das {@code P} vagas do executor (uma conexão do pool do limitador para
 * cada uma). Cada requisição tem o próprio prazo, contado da chegada, com a espera no grupo e pela
 * vaga incluídas: sem vaga no prazo, {@link FailureClass#SATURATED}; com o comando em voo depois do
 * prazo, {@link FailureClass#UNAVAILABLE}; trava não obtida pelo {@code lock_timeout}, {@link
 * FailureClass#CONTENDED}.
 *
 * <p>Cada comando devolve a vaga ao terminar. Se a chave tem um grupo à espera, a primeira
 * requisição dele passa a liderar e disputa uma vaga na própria thread, atrás de quem já esperava,
 * de modo que uma chave quente não segura a vaga entre um grupo e outro. Quem lidera e não consegue
 * vaga no prazo passa a vez à seguinte. A entrada da chave sai do mapa quando não há mais grupo,
 * também quando o comando termina com um {@link Error}. O mapa tem teto: sem lugar para uma chave
 * nova, a requisição sai em {@link FailureClass#SATURATED}.
 */
public final class KeyCoalescer implements AutoCloseable {

  private static final String CONTENDED_STATE = "55P03";

  private final BucketStateRepository store;
  private final Semaphore slots;
  private final ThreadPoolExecutor executor;
  private final int maxKeys;
  private final ConcurrentHashMap<KeyRef, Lane> lanes = new ConcurrentHashMap<>();

  public KeyCoalescer(BucketStateRepository store, int slots, int maxKeys) {
    if (slots < 1) {
      throw new IllegalArgumentException("rate limit executor needs at least one slot");
    }
    if (maxKeys < 1) {
      throw new IllegalArgumentException("rate limit key map needs room for one key");
    }
    this.store = Objects.requireNonNull(store, "store");
    this.slots = new Semaphore(slots, true);
    this.maxKeys = maxKeys;
    this.executor =
        new ThreadPoolExecutor(
            slots,
            slots,
            0,
            TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(),
            Thread.ofPlatform().name("okei-ratelimit-", 0).daemon(true).factory());
  }

  /**
   * Decide a requisição da chave {@code key} até {@code deadlineNanos} (pelo {@link
   * System#nanoTime}).
   */
  public StoreResult decide(byte[] key, long capacity, long perMinute, long deadlineNanos) {
    return decide(key, capacity, perMinute, deadlineNanos, BucketAdmission.ANY);
  }

  /**
   * O mesmo, com {@code admission} conferida no comando em voo, antes do consumo: a chave que ela
   * recusa sai em {@link StoreResult.NoRoom}. A admissão é da classe do balde: a mesma chave vem
   * sempre com a mesma.
   */
  public StoreResult decide(
      byte[] key, long capacity, long perMinute, long deadlineNanos, BucketAdmission admission) {
    KeyRef ref = new KeyRef(key);
    Waiter me = new Waiter();
    Lane lane;
    while (true) {
      if (!lanes.containsKey(ref) && lanes.size() >= maxKeys) {
        return new StoreResult.Failed(FailureClass.SATURATED);
      }
      lane = lanes.computeIfAbsent(ref, any -> new Lane(ref, key, capacity, perMinute, admission));
      synchronized (lane) {
        if (lane.closed) {
          continue;
        }
        if (lane.next.size() >= capacity) {
          return new StoreResult.QueueFull();
        }
        lane.next.add(me);
        if (!lane.led) {
          lane.led = true;
          me.lead();
        }
      }
      break;
    }
    try {
      if (me.awaitTurn(deadlineNanos)) {
        launch(lane, deadlineNanos);
        me.awaitResult(deadlineNanos);
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
    return settle(lane, me);
  }

  /** Pega uma vaga dentro do prazo e entrega ao executor o grupo que espera, com quem lidera. */
  private void launch(Lane lane, long deadlineNanos) throws InterruptedException {
    if (!slots.tryAcquire(Math.max(0, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS)) {
      return;
    }
    List<Waiter> group;
    synchronized (lane) {
      group = new ArrayList<>(lane.next);
      lane.next.clear();
      lane.inFlight = true;
    }
    try {
      executor.execute(() -> run(lane, group));
    } catch (RuntimeException | Error rejected) {
      finish(lane);
      group.forEach(waiter -> waiter.complete(new StoreResult.Failed(FailureClass.SATURATED)));
    }
  }

  /**
   * O resultado da requisição. Sem resultado no prazo, ela sai do grupo e, se liderava sem ter
   * conseguido vaga, passa a vez.
   */
  private StoreResult settle(Lane lane, Waiter me) {
    synchronized (lane) {
      boolean waiting = lane.next.remove(me);
      StoreResult result =
          me.complete(
              new StoreResult.Failed(
                  lane.inFlight || !waiting ? FailureClass.UNAVAILABLE : FailureClass.SATURATED));
      if (waiting && me.leads()) {
        handOver(lane);
      }
      return result;
    }
  }

  /** Roda um comando para o grupo e devolve a vaga. */
  private void run(Lane lane, List<Waiter> group) {
    try {
      List<Waiter> live = group.stream().filter(waiter -> !waiter.isDone()).toList();
      if (!live.isEmpty()) {
        decideGroup(lane, live);
      }
    } finally {
      finish(lane);
    }
  }

  /** Fim do comando em voo, qualquer que tenha sido o desfecho. */
  private void finish(Lane lane) {
    slots.release();
    synchronized (lane) {
      lane.inFlight = false;
      handOver(lane);
    }
  }

  /** Passa a vez à primeira requisição do grupo; sem grupo, tira a chave do mapa. */
  private void handOver(Lane lane) {
    Waiter heir = lane.next.peek();
    if (heir != null) {
      heir.lead();
      return;
    }
    lane.led = false;
    lane.closed = true;
    lanes.remove(lane.ref, lane);
  }

  private void decideGroup(Lane lane, List<Waiter> group) {
    try {
      if (!lane.admission.admits(lane.key)) {
        group.forEach(waiter -> waiter.complete(new StoreResult.NoRoom()));
        return;
      }
      Batch batch = store.tryConsume(lane.key, group.size(), lane.capacity, lane.perMinute);
      for (int i = 0; i < group.size(); i++) {
        group.get(i).complete(new StoreResult.Measured(i, batch));
      }
    } catch (RuntimeException | Error failure) {
      // O Error também responde ao grupo; ele não vai ao log, porque a mensagem pode trazer a
      // chave.
      StoreResult failed = new StoreResult.Failed(classify(failure));
      group.forEach(waiter -> waiter.complete(failed));
    }
  }

  /** {@link FailureClass#CONTENDED} quando a causa é o 55P03 do {@code lock_timeout}. */
  static FailureClass classify(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql && CONTENDED_STATE.equals(sql.getSQLState())) {
        return FailureClass.CONTENDED;
      }
    }
    return FailureClass.UNAVAILABLE;
  }

  /** Requisições à espera do próximo comando, somadas em todas as chaves. */
  public int waiting() {
    int total = 0;
    for (Lane lane : lanes.values()) {
      synchronized (lane) {
        total += lane.next.size();
      }
    }
    return total;
  }

  /** Threads vivas do executor, no máximo as vagas. */
  public int threads() {
    return executor.getPoolSize();
  }

  @Override
  public void close() {
    executor.shutdownNow();
  }

  /** Estado de uma chave: o grupo que espera, quem lidera e o comando em voo. */
  private static final class Lane {
    final KeyRef ref;
    final byte[] key;
    final long capacity;
    final long perMinute;
    final BucketAdmission admission;

    /** O grupo do próximo comando, na ordem de chegada, com quem lidera em primeiro. */
    final ArrayDeque<Waiter> next = new ArrayDeque<>();

    /** Alguém disputa a vaga ou há comando em voo: quem chega só espera. */
    boolean led;

    boolean inFlight;
    boolean closed;

    Lane(KeyRef ref, byte[] key, long capacity, long perMinute, BucketAdmission admission) {
      this.ref = ref;
      this.key = key;
      this.capacity = capacity;
      this.perMinute = perMinute;
      this.admission = admission;
    }
  }

  /** Uma requisição à espera da vez de liderar ou do resultado. */
  private static final class Waiter {
    private @Nullable StoreResult result;
    private boolean leads;

    /** Guarda o resultado, se ainda não há um, e devolve o que vale. */
    synchronized StoreResult complete(StoreResult value) {
      StoreResult settled = result;
      if (settled == null) {
        settled = value;
        result = value;
        notifyAll();
      }
      return settled;
    }

    synchronized boolean isDone() {
      return result != null;
    }

    synchronized void lead() {
      leads = true;
      notifyAll();
    }

    synchronized boolean leads() {
      return leads;
    }

    /** Espera a vez ou o resultado; {@code true} se é a vez desta requisição e não há resultado. */
    synchronized boolean awaitTurn(long deadlineNanos) throws InterruptedException {
      while (result == null && !leads && remaining(deadlineNanos) > 0) {
        TimeUnit.NANOSECONDS.timedWait(this, remaining(deadlineNanos));
      }
      return result == null && leads;
    }

    synchronized void awaitResult(long deadlineNanos) throws InterruptedException {
      while (result == null && remaining(deadlineNanos) > 0) {
        TimeUnit.NANOSECONDS.timedWait(this, remaining(deadlineNanos));
      }
    }

    private static long remaining(long deadlineNanos) {
      return deadlineNanos - System.nanoTime();
    }
  }

  /** Chave de mapa sobre os bytes do resumo. */
  private record KeyRef(byte[] bytes) {
    @Override
    public boolean equals(Object other) {
      return other instanceof KeyRef ref && Arrays.equals(bytes, ref.bytes);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
      return "KeyRef[redacted]";
    }
  }
}
