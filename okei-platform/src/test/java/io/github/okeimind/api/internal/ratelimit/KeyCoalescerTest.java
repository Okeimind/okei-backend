package io.github.okeimind.api.internal.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.bucket4j.distributed.proxy.AbstractProxyManager;
import io.github.bucket4j.distributed.proxy.ClientSideConfig;
import io.github.bucket4j.distributed.remote.CommandResult;
import io.github.bucket4j.distributed.remote.MutableBucketEntry;
import io.github.bucket4j.distributed.remote.Request;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Coalescedor por chave: um comando em voo por chave; as requisições que chegam com ele em voo
 * esperam juntas, sem vaga do executor, e o comando seguinte decide o grupo inteiro de uma vez,
 * aprovando as primeiras na ordem de chegada; a que seria a capacidade mais um do grupo recebe a
 * recusa na hora, sem SQL; chaves diferentes não esperam uma pela outra; as threads do executor não
 * passam das vagas; a vaga volta entre um grupo e outro; quem venceu o prazo sai do grupo, e um
 * erro no comando não prende a chave. O teste segura o comando no gerenciador, sem {@code sleep}.
 */
class KeyCoalescerTest {

  private static final long FAR = Duration.ofSeconds(30).toNanos();

  private final ExecutorService callers = Executors.newFixedThreadPool(256);
  private final List<KeyCoalescer> opened = new ArrayList<>();

  @AfterEach
  void close() {
    callers.shutdownNow();
    opened.forEach(KeyCoalescer::close);
  }

  @Test
  void requestsArrivingDuringACommandAreDecidedTogetherByTheNextCommand() throws Exception {
    GateStore store = new GateStore();
    KeyCoalescer coalescer = coalescer(store, 4);
    byte[] key = key(1);

    Future<StoreResult> leader = call(coalescer, key, 100);
    assertThat(store.entered.await(10, TimeUnit.SECONDS)).isTrue();
    List<Future<StoreResult>> group = new ArrayList<>();
    for (int i = 0; i < 100; i++) {
      group.add(call(coalescer, key, 100));
    }
    awaitWaiting(coalescer, 100);

    StoreResult overflow = coalescer.decide(key, 100, 600, System.nanoTime() + FAR);
    assertThat(overflow).isInstanceOf(StoreResult.QueueFull.class);
    assertThat(store.commands.get()).isEqualTo(1);

    store.open.countDown();
    assertThat(leader.get(10, TimeUnit.SECONDS)).isInstanceOf(StoreResult.Measured.class);
    int approved = 0;
    java.util.Set<StoreResult.Batch> batches = new java.util.HashSet<>();
    for (Future<StoreResult> member : group) {
      StoreResult.Measured measured = (StoreResult.Measured) member.get(10, TimeUnit.SECONDS);
      assertThat(measured.batch().requested()).isEqualTo(100);
      batches.add(measured.batch());
      approved += measured.approved() ? 1 : 0;
    }
    // O líder gastou 1 das 100; o grupo de 100 levou as 99 que sobravam num comando só.
    assertThat(approved).isEqualTo(99);
    assertThat(batches).hasSize(1);
    assertThat(((StoreResult.Measured) leader.get()).batch().requested()).isEqualTo(1);
  }

  @Test
  void approvalGoesToTheFirstArrivalsOfTheGroup() throws Exception {
    GateStore store = new GateStore();
    KeyCoalescer coalescer = coalescer(store, 4);
    byte[] key = key(2);
    Future<StoreResult> leader = call(coalescer, key, 10);
    assertThat(store.entered.await(10, TimeUnit.SECONDS)).isTrue();
    List<Future<StoreResult>> group = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      group.add(call(coalescer, key, 10));
      awaitWaiting(coalescer, i + 1);
    }

    store.open.countDown();
    leader.get(10, TimeUnit.SECONDS);
    List<Integer> positions = new ArrayList<>();
    List<Boolean> approved = new ArrayList<>();
    for (Future<StoreResult> member : group) {
      StoreResult.Measured measured = (StoreResult.Measured) member.get(10, TimeUnit.SECONDS);
      positions.add(measured.position());
      approved.add(measured.approved());
    }

    assertThat(positions).containsExactly(0, 1, 2, 3, 4, 5, 6, 7, 8, 9);
    assertThat(approved)
        .containsExactly(true, true, true, true, true, true, true, true, true, false);
  }

  /** A chave que a admissão recusa sai sem comando de consumo, e a que ela aceita consome. */
  @Test
  void keyWithoutRoomInTheTableConsumesNothing() {
    GateStore store = new GateStore();
    store.open.countDown();
    KeyCoalescer coalescer = coalescer(store, 1);
    long deadline = System.nanoTime() + FAR;

    assertThat(coalescer.decide(key(20), 100, 600, deadline, key -> false))
        .isInstanceOf(StoreResult.NoRoom.class);
    assertThat(store.commands.get()).isZero();
    assertThat(coalescer.decide(key(22), 100, 600, deadline, key -> true))
        .isInstanceOf(StoreResult.Measured.class);
    assertThat(store.order).containsExactly(id(key(22)));
  }

  /**
   * A admissão que falha conta como falha do armazenamento e devolve a vaga. As duas requisições
   * levam a mesma admissão: a resposta sai antes de a chave deixar o mapa, e a segunda ainda pode
   * entrar no grupo da primeira.
   */
  @Test
  void failingAdmissionIsAStoreFailure() {
    GateStore store = new GateStore();
    store.open.countDown();
    KeyCoalescer coalescer = coalescer(store, 1);
    long deadline = System.nanoTime() + FAR;
    AtomicInteger checks = new AtomicInteger();
    BucketAdmission failsOnce =
        key -> {
          if (checks.incrementAndGet() == 1) {
            throw new IllegalStateException("count failed");
          }
          return true;
        };

    assertThat(coalescer.decide(key(21), 100, 600, deadline, failsOnce))
        .isEqualTo(new StoreResult.Failed(StoreResult.FailureClass.UNAVAILABLE));
    assertThat(store.commands.get()).isZero();
    assertThat(coalescer.decide(key(21), 100, 600, deadline, failsOnce))
        .isInstanceOf(StoreResult.Measured.class);
    assertThat(checks.get()).isEqualTo(2);
  }

  @Test
  void otherKeysDoNotWaitForAHeldKey() throws Exception {
    GateStore store = new GateStore();
    KeyCoalescer coalescer = coalescer(store, 2);
    call(coalescer, key(3), 100);
    assertThat(store.entered.await(10, TimeUnit.SECONDS)).isTrue();

    StoreResult other = coalescer.decide(key(4), 100, 600, System.nanoTime() + FAR);

    assertThat(other).isInstanceOf(StoreResult.Measured.class);
    store.open.countDown();
  }

  @Test
  void executorNeverHasMoreThreadsThanSlotsAndTheRestIsSaturated() throws Exception {
    GateStore store = new GateStore(3);
    store.holdAll = true;
    KeyCoalescer coalescer = coalescer(store, 3);
    for (int i = 0; i < 3; i++) {
      call(coalescer, key(10 + i), 100);
    }
    assertThat(store.entered.await(10, TimeUnit.SECONDS)).isTrue();

    for (int i = 0; i < 20; i++) {
      StoreResult result =
          coalescer.decide(
              key(50 + i), 100, 600, System.nanoTime() + Duration.ofMillis(5).toNanos());
      assertThat(result).isEqualTo(new StoreResult.Failed(StoreResult.FailureClass.SATURATED));
      assertThat(coalescer.threads()).isLessThanOrEqualTo(3);
    }
    assertThat(store.commands.get()).isEqualTo(3);
    store.open.countDown();
  }

  /** A vaga volta entre um grupo e outro da mesma chave: quem já esperava por ela passa antes. */
  @Test
  void aHotKeyGivesItsSlotBackBetweenGroups() throws Exception {
    GateStore store = new GateStore();
    KeyCoalescer coalescer = coalescer(store, 1);
    // Sem a ordem de chegada, a chave quente só às vezes passaria na frente; a corrida não prova.
    assertThat(slots(coalescer).isFair()).isTrue();
    byte[] hot = key(5);
    byte[] other = key(6);
    Future<StoreResult> leader = call(coalescer, hot, 100);
    assertThat(store.entered.await(10, TimeUnit.SECONDS)).isTrue();
    List<Future<StoreResult>> group = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      group.add(call(coalescer, hot, 100));
    }
    awaitWaiting(coalescer, 5);
    Future<StoreResult> victim = call(coalescer, other, 100);
    awaitTrue(() -> slots(coalescer).hasQueuedThreads());

    store.open.countDown();

    assertThat(victim.get(10, TimeUnit.SECONDS)).isInstanceOf(StoreResult.Measured.class);
    leader.get(10, TimeUnit.SECONDS);
    for (Future<StoreResult> member : group) {
      StoreResult.Measured measured = (StoreResult.Measured) member.get(10, TimeUnit.SECONDS);
      assertThat(measured.approved()).isTrue();
      assertThat(measured.batch().requested()).isEqualTo(5);
    }
    assertThat(store.order).containsExactly(id(hot), id(other), id(hot));
    assertIdle(coalescer, 1);
  }

  /** Quem lidera e não consegue vaga no prazo passa a vez a quem ainda tem prazo. */
  @Test
  void aLeaderWithoutASlotHandsTheGroupToTheNextOne() throws Exception {
    GateStore store = new GateStore();
    KeyCoalescer coalescer = coalescer(store, 1);
    call(coalescer, key(7), 100);
    assertThat(store.entered.await(10, TimeUnit.SECONDS)).isTrue();
    byte[] key = key(8);
    Future<StoreResult> leader =
        callers.submit(() ->
            coalescer.decide(key, 100, 600, System.nanoTime() + Duration.ofMillis(500).toNanos()));
    awaitTrue(() -> slots(coalescer).hasQueuedThreads());
    Future<StoreResult> follower = call(coalescer, key, 100);

    assertThat(leader.get(10, TimeUnit.SECONDS))
        .isEqualTo(new StoreResult.Failed(StoreResult.FailureClass.SATURATED));
    store.open.countDown();

    assertThat(follower.get(10, TimeUnit.SECONDS)).isInstanceOf(StoreResult.Measured.class);
    assertIdle(coalescer, 1);
  }

  /** Quem venceu o prazo sai do grupo: não ocupa lugar nele nem gasta ficha no comando seguinte. */
  @Test
  void requestsPastTheirDeadlineLeaveTheGroup() throws Exception {
    GateStore store = new GateStore();
    KeyCoalescer coalescer = coalescer(store, 1);
    byte[] key = key(9);
    Future<StoreResult> leader = call(coalescer, key, 3);
    assertThat(store.entered.await(10, TimeUnit.SECONDS)).isTrue();
    for (int i = 0; i < 6; i++) {
      assertThat(coalescer.decide(key, 3, 600, System.nanoTime() + Duration.ofMillis(5).toNanos()))
          .as("request %d past its deadline", i + 1)
          .isEqualTo(new StoreResult.Failed(StoreResult.FailureClass.UNAVAILABLE));
    }
    assertThat(coalescer.waiting()).isZero();

    List<Future<StoreResult>> group = List.of(call(coalescer, key, 3), call(coalescer, key, 3));
    awaitWaiting(coalescer, 2);
    store.open.countDown();

    leader.get(10, TimeUnit.SECONDS);
    for (Future<StoreResult> member : group) {
      StoreResult.Measured measured = (StoreResult.Measured) member.get(10, TimeUnit.SECONDS);
      assertThat(measured.batch().requested()).isEqualTo(2);
      assertThat(measured.approved()).isTrue();
    }
    assertIdle(coalescer, 1);
  }

  /** Um {@code Error} no comando responde ao grupo e não prende a chave nem a vaga. */
  @Test
  void anErrorInTheCommandDoesNotHoldTheKey() throws Exception {
    GateStore store = new GateStore();
    store.error = new StackOverflowError("test");
    KeyCoalescer coalescer = coalescer(store, 1);
    byte[] key = key(11);
    Future<StoreResult> leader = call(coalescer, key, 100);
    assertThat(store.entered.await(10, TimeUnit.SECONDS)).isTrue();
    Future<StoreResult> follower = call(coalescer, key, 100);
    awaitWaiting(coalescer, 1);

    store.open.countDown();

    assertThat(leader.get(5, TimeUnit.SECONDS))
        .isEqualTo(new StoreResult.Failed(StoreResult.FailureClass.UNAVAILABLE));
    assertThat(follower.get(5, TimeUnit.SECONDS)).isInstanceOf(StoreResult.Measured.class);
    assertThat(coalescer.decide(key, 100, 600, System.nanoTime() + FAR))
        .isInstanceOf(StoreResult.Measured.class);
    assertIdle(coalescer, 1);
  }

  /** Executor encerrado: a requisição sai como falta de vaga, sem exceção e sem prender a chave. */
  @Test
  void aClosedExecutorIsSaturated() {
    KeyCoalescer coalescer = coalescer(new GateStore(), 1);
    coalescer.close();

    for (int i = 0; i < 2; i++) {
      assertThat(coalescer.decide(key(12), 100, 600, System.nanoTime() + FAR))
          .isEqualTo(new StoreResult.Failed(StoreResult.FailureClass.SATURATED));
    }
    assertIdle(coalescer, 1);
  }

  @Test
  void lockTimeoutIsContentionAndAnyOtherErrorIsUnavailable() {
    java.sql.SQLException contended = new java.sql.SQLException("lock timeout", "55P03");
    assertThat(KeyCoalescer.classify(new RuntimeException(contended)))
        .isEqualTo(StoreResult.FailureClass.CONTENDED);
    assertThat(KeyCoalescer.classify(new RuntimeException(new java.sql.SQLException("x", "57014"))))
        .isEqualTo(StoreResult.FailureClass.UNAVAILABLE);
    assertThat(KeyCoalescer.classify(new IllegalStateException("down")))
        .isEqualTo(StoreResult.FailureClass.UNAVAILABLE);
  }

  private KeyCoalescer coalescer(GateStore store, int slots) {
    KeyCoalescer coalescer = new KeyCoalescer(new BucketStateRepository(store), slots, 10_000);
    opened.add(coalescer);
    return coalescer;
  }

  private Future<StoreResult> call(KeyCoalescer coalescer, byte[] key, long capacity) {
    return callers.submit(() -> coalescer.decide(key, capacity, 600, System.nanoTime() + FAR));
  }

  /** Espera, sem {@code sleep}, até o grupo da chave ter {@code count} requisições. */
  private static void awaitWaiting(KeyCoalescer coalescer, int count) throws InterruptedException {
    long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (coalescer.waiting() < count && System.nanoTime() < until) {
      Thread.onSpinWait();
    }
    assertThat(coalescer.waiting()).isEqualTo(count);
  }

  /** Sem comando em voo: nenhuma chave no mapa e todas as vagas de volta. */
  private static void assertIdle(KeyCoalescer coalescer, int slots) {
    Map<?, ?> lanes = (Map<?, ?>) ReflectionTestUtils.getField(coalescer, "lanes");
    awaitTrue(() -> lanes.isEmpty() && slots(coalescer).availablePermits() == slots);
    assertThat(lanes).isEmpty();
    assertThat(slots(coalescer).availablePermits()).isEqualTo(slots);
  }

  private static Semaphore slots(KeyCoalescer coalescer) {
    return (Semaphore) ReflectionTestUtils.getField(coalescer, "slots");
  }

  private static void awaitTrue(BooleanSupplier condition) {
    long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (!condition.getAsBoolean() && System.nanoTime() < until) {
      Thread.onSpinWait();
    }
    assertThat(condition.getAsBoolean()).isTrue();
  }

  private static String id(byte[] key) {
    return java.util.HexFormat.of().formatHex(key);
  }

  private static byte[] key(int value) {
    byte[] key = new byte[32];
    key[0] = (byte) value;
    key[1] = (byte) (value >> 8);
    return key;
  }

  /**
   * Gerenciador em memória, com o tempo parado, que segura o primeiro comando (ou todos, com {@link
   * #holdAll}) até {@link #open}.
   */
  private static final class GateStore extends AbstractProxyManager<byte[]> {

    final CountDownLatch entered;
    final CountDownLatch open = new CountDownLatch(1);
    final AtomicInteger commands = new AtomicInteger();
    private final Map<String, byte[]> states = new HashMap<>();

    /** Chave de cada comando, na ordem em que chegou ao gerenciador. */
    final List<String> order = Collections.synchronizedList(new ArrayList<>());

    volatile boolean holdAll;

    /** Erro do primeiro comando, depois de {@link #open}. */
    volatile @Nullable Error error;

    GateStore() {
      this(1);
    }

    GateStore(int holders) {
      super(ClientSideConfig.getDefault());
      entered = new CountDownLatch(holders);
    }

    @Override
    protected <T> CommandResult<T> execute(byte[] key, Request<T> request) {
      int command = commands.incrementAndGet();
      if (order.isEmpty() || !order.getLast().equals(id(key))) {
        order.add(id(key));
      }
      if (command == 1 || holdAll) {
        entered.countDown();
        try {
          open.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
        Error thrown = error;
        if (thrown != null) {
          throw thrown;
        }
      }
      synchronized (this) {
        String id = id(key);
        MutableBucketEntry entry = new MutableBucketEntry(states.get(id));
        CommandResult<T> result = request.getCommand().execute(entry, 0L);
        if (entry.isStateModified()) {
          states.put(id, entry.getStateBytes(request.getBackwardCompatibilityVersion()));
        }
        return result;
      }
    }

    @Override
    protected <T> CompletableFuture<CommandResult<T>> executeAsync(byte[] key, Request<T> request) {
      throw new UnsupportedOperationException();
    }

    @Override
    protected CompletableFuture<Void> removeAsync(byte[] key) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void removeProxy(byte[] key) {}

    @Override
    public boolean isAsyncModeSupported() {
      return false;
    }
  }
}
