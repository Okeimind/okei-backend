package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.okeimind.privacy.internal.keys.SignerKeyRepository;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.adapters.worm.LocalWormAdapter;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Leitura concorrente com a destruição, na instância que destrói: depois que a destruição volta,
 * nenhuma leitura devolve a chave, nem a de um desembrulho que leu a linha antes do {@code COMMIT}
 * e tenta gravar no cache depois da retirada. Sem banco: keystore em memória e principal com um
 * {@code DataSource} de mentira.
 */
class KeyDestructionCacheTest {

  @TempDir Path directory;

  private static final MutableClock CLOCK =
      new MutableClock(Instant.parse("2026-12-13T04:00:00.500Z"), ZoneOffset.UTC);

  /** Lápides do principal em memória. */
  private static final class MemoryTombstones
      implements io.github.okeimind.privacy.internal.keys.SignerKeyTombstoneRepository {
    private final Map<UUID, Tombstone> rows = new ConcurrentHashMap<>();

    @Override
    public boolean insertIfAbsent(Tombstone tombstone) {
      return rows.putIfAbsent(tombstone.keyRef(), tombstone) == null;
    }

    @Override
    public Map<UUID, Tombstone> all() {
      return Map.copyOf(rows);
    }
  }

  /** Repositório que segura a leitura da linha de uma chave até a destruição terminar. */
  private static final class HoldingRepository implements SignerKeyRepository {
    private final SignerKeyRepository delegate;
    private volatile UUID held;
    final CountDownLatch rowRead = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);

    HoldingRepository(SignerKeyRepository delegate) {
      this.delegate = delegate;
    }

    @Override
    public Optional<StoredSignerKey> signerKey(UUID keyRef) {
      Optional<StoredSignerKey> row = delegate.signerKey(keyRef);
      if (keyRef.equals(held)) {
        held = null;
        rowRead.countDown();
        try {
          release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      return row;
    }

    @Override
    public Optional<StoredDataKey> activeDataKey() {
      return delegate.activeDataKey();
    }

    @Override
    public Optional<StoredDataKey> dataKey(int version) {
      return delegate.dataKey(version);
    }

    @Override
    public void insertDataKeyIfAbsent(int version, byte[] wrapped, Instant createdAt) {
      delegate.insertDataKeyIfAbsent(version, wrapped, createdAt);
    }

    @Override
    public void insertSignerKey(StoredSignerKey key, Instant createdAt) {
      delegate.insertSignerKey(key, createdAt);
    }

    @Override
    public boolean destroy(Tombstone tombstone, Runnable beforeCommit) {
      return delegate.destroy(tombstone, beforeCommit);
    }

    @Override
    public Set<UUID> destroyAll(Collection<Tombstone> tombstones) {
      return delegate.destroyAll(tombstones);
    }

    @Override
    public Map<UUID, Tombstone> tombstoneLog() {
      return delegate.tombstoneLog();
    }

    @Override
    public Map<UUID, KeyEnvironment> presentKeys(Collection<UUID> keyRefs) {
      return delegate.presentKeys(keyRefs);
    }
  }

  private KeyDestruction destruction(KeyService keys, SignerKeyRepository repository)
      throws Exception {
    DataSource main = mock(DataSource.class);
    when(main.getConnection()).thenReturn(mock(Connection.class));
    return new KeyDestruction(
        keys,
        repository,
        new MemoryTombstones(),
        new LocalWormAdapter(directory.resolve("worm")),
        main,
        DestructionScopeResolver.NONE,
        KeyDestructionHook.NONE);
  }

  @Test
  void unwrapThatReadTheRowBeforeTheCommitDoesNotPutTheKeyBackInTheCache() throws Exception {
    HoldingRepository repository = new HoldingRepository(new InMemorySignerKeyRepository());
    KeyService keys = new KeyService(repository, new InMemoryKms(), CLOCK);
    UUID keyRef = keys.create(UUID.randomUUID(), KeyEnvironment.PRODUCTION);
    KeyDestruction destruction = destruction(keys, repository);
    repository.held = keyRef;
    ExecutorService reader = Executors.newSingleThreadExecutor();
    try {
      Future<SignerSubkeys> before = reader.submit(() -> keys.subkeys(keyRef));
      assertThat(repository.rowRead.await(30, TimeUnit.SECONDS)).isTrue();

      destruction.destroy(
          keyRef, KeyEnvironment.PRODUCTION, DestructionReason.RETENTION, CLOCK.instant(), null);
      repository.release.countDown();
      assertThat(before.get(30, TimeUnit.SECONDS))
          .as("a leitura que começou antes da destruição volta a quem chamou")
          .isNotNull();

      assertThatThrownBy(() -> keys.subkeys(keyRef))
          .as("depois da destruição, nem o cache devolve a chave")
          .isInstanceOf(SignerKeyNotFoundException.class);
    } finally {
      reader.shutdownNow();
    }
  }

  @Test
  void readersRacingTheDestructionNeverGetTheKeyAfterItReturns() throws Exception {
    InMemorySignerKeyRepository repository = new InMemorySignerKeyRepository();
    KeyService keys = new KeyService(repository, new InMemoryKms(), CLOCK);
    KeyDestruction destruction = destruction(keys, repository);
    AtomicInteger violations = new AtomicInteger();
    AtomicInteger reads = new AtomicInteger();
    for (int round = 0; round < 200; round++) {
      UUID keyRef = keys.create(UUID.randomUUID(), KeyEnvironment.SANDBOX);
      boolean evictToo = round % 2 == 0;
      AtomicLong destroyedAt = new AtomicLong(Long.MAX_VALUE);
      AtomicBoolean stop = new AtomicBoolean();
      ExecutorService readers = Executors.newFixedThreadPool(6);
      List<Future<?>> running = new ArrayList<>();
      for (int i = 0; i < 6; i++) {
        running.add(
            readers.submit(() -> {
              while (!stop.get()) {
                long started = System.nanoTime();
                try {
                  keys.subkeys(keyRef);
                  reads.incrementAndGet();
                  if (started > destroyedAt.get()) {
                    violations.incrementAndGet();
                  }
                } catch (SignerKeyNotFoundException e) {
                  // esperado depois da destruição
                }
                if (evictToo) {
                  keys.evict(keyRef);
                }
              }
            }));
      }
      Thread.sleep(1);
      destruction.destroy(
          keyRef, KeyEnvironment.SANDBOX, DestructionReason.DATA_SUBJECT, CLOCK.instant(), null);
      destroyedAt.set(System.nanoTime());
      Thread.sleep(2);
      stop.set(true);
      for (Future<?> future : running) {
        future.get(30, TimeUnit.SECONDS);
      }
      readers.shutdown();
    }
    assertThat(reads.get()).isPositive();
    assertThat(violations.get()).as("leituras com a chave depois da destruição").isZero();
  }
}
