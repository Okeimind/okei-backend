package io.github.okeimind.api.internal.ratelimit;

import io.github.okeimind.api.internal.ratelimit.StoreResult.Batch;
import io.github.okeimind.api.internal.ratelimit.StoreResult.FailureClass;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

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
 * <p>A thread que terminou um comando roda o grupo seguinte da mesma chave com a mesma vaga, e a
 * entrada da chave sai do mapa quando não há mais grupo. O mapa tem teto: sem lugar para uma chave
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
    this.slots = new Semaphore(slots);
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
    KeyRef ref = new KeyRef(key);
    Waiter me = new Waiter();
    Lane lane;
    boolean leads;
    while (true) {
      if (!lanes.containsKey(ref) && lanes.size() >= maxKeys) {
        return new StoreResult.Failed(FailureClass.SATURATED);
      }
      lane = lanes.computeIfAbsent(ref, any -> new Lane(key, capacity, perMinute));
      synchronized (lane) {
        if (lane.closed) {
          continue;
        }
        if (!lane.inFlight) {
          lane.inFlight = true;
          leads = true;
        } else if (lane.next.size() >= capacity) {
          return new StoreResult.QueueFull();
        } else {
          lane.next.add(me);
          leads = false;
        }
      }
      break;
    }
    if (leads && !launch(ref, lane, me, deadlineNanos)) {
      return new StoreResult.Failed(FailureClass.SATURATED);
    }
    return await(lane, me, deadlineNanos);
  }

  /** Pega uma vaga dentro do prazo e entrega o grupo ao executor. */
  private boolean launch(KeyRef ref, Lane lane, Waiter leader, long deadlineNanos) {
    boolean slot;
    try {
      slot = slots.tryAcquire(Math.max(0, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      slot = false;
    }
    if (!slot) {
      List<Waiter> stranded;
      synchronized (lane) {
        stranded = new ArrayList<>(lane.next);
        lane.next.clear();
        lane.inFlight = false;
        lane.closed = true;
        lanes.remove(ref, lane);
      }
      stranded.forEach(waiter -> waiter.complete(new StoreResult.Failed(FailureClass.SATURATED)));
      return false;
    }
    try {
      executor.execute(() -> run(ref, lane, List.of(leader)));
    } catch (RuntimeException rejected) {
      slots.release();
      throw rejected;
    }
    return true;
  }

  private StoreResult await(Lane lane, Waiter me, long deadlineNanos) {
    try {
      return me.result.get(Math.max(0, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (TimeoutException late) {
      synchronized (lane) {
        lane.next.remove(me);
      }
      StoreResult timedOut = new StoreResult.Failed(FailureClass.UNAVAILABLE);
      return me.result.complete(timedOut) ? timedOut : me.result.join();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      StoreResult cut = new StoreResult.Failed(FailureClass.UNAVAILABLE);
      return me.result.complete(cut) ? cut : me.result.join();
    } catch (ExecutionException impossible) {
      return new StoreResult.Failed(FailureClass.UNAVAILABLE);
    }
  }

  /** Roda os grupos da chave, um comando por vez, enquanto houver grupo. */
  private void run(KeyRef ref, Lane lane, List<Waiter> first) {
    try {
      List<Waiter> group = first;
      while (true) {
        List<Waiter> live = group.stream().filter(waiter -> !waiter.result.isDone()).toList();
        if (!live.isEmpty()) {
          decideGroup(lane, live);
        }
        synchronized (lane) {
          if (lane.next.isEmpty()) {
            lane.inFlight = false;
            lane.closed = true;
            lanes.remove(ref, lane);
            return;
          }
          group = new ArrayList<>(lane.next);
          lane.next.clear();
        }
      }
    } finally {
      slots.release();
    }
  }

  private void decideGroup(Lane lane, List<Waiter> group) {
    try {
      Batch batch = store.tryConsume(lane.key, group.size(), lane.capacity, lane.perMinute);
      for (int i = 0; i < group.size(); i++) {
        group.get(i).complete(new StoreResult.Measured(i, batch));
      }
    } catch (RuntimeException failure) {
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

  /** Estado de uma chave: comando em voo e o grupo que espera o próximo. */
  private static final class Lane {
    final byte[] key;
    final long capacity;
    final long perMinute;
    final ArrayDeque<Waiter> next = new ArrayDeque<>();
    boolean inFlight;
    boolean closed;

    Lane(byte[] key, long capacity, long perMinute) {
      this.key = key;
      this.capacity = capacity;
      this.perMinute = perMinute;
    }
  }

  /** Uma requisição à espera do resultado. */
  private static final class Waiter {
    final CompletableFuture<StoreResult> result = new CompletableFuture<>();

    void complete(StoreResult value) {
      result.complete(value);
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
