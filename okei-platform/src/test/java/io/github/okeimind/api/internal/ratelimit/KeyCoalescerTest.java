package io.github.okeimind.api.internal.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.bucket4j.distributed.proxy.AbstractProxyManager;
import io.github.bucket4j.distributed.proxy.ClientSideConfig;
import io.github.bucket4j.distributed.remote.CommandResult;
import io.github.bucket4j.distributed.remote.MutableBucketEntry;
import io.github.bucket4j.distributed.remote.Request;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Coalescedor por chave: um comando em voo por chave; as requisições que chegam com ele em voo
 * esperam juntas, sem vaga do executor, e o comando seguinte decide o grupo inteiro de uma vez,
 * aprovando as primeiras na ordem de chegada; a que seria a capacidade mais um do grupo recebe a
 * recusa na hora, sem SQL; chaves diferentes não esperam uma pela outra; as threads do executor não
 * passam das vagas. O teste segura o comando no gerenciador, sem {@code sleep}.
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
    volatile boolean holdAll;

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
      if (command == 1 || holdAll) {
        entered.countDown();
        try {
          open.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
      }
      synchronized (this) {
        String id = java.util.HexFormat.of().formatHex(key);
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
