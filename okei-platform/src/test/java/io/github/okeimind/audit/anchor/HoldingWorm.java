package io.github.okeimind.audit.anchor;

import io.github.okeimind.shared.WormBucketLock;
import io.github.okeimind.shared.WormEnvironment;
import io.github.okeimind.shared.WormException;
import io.github.okeimind.shared.WormPort;
import io.github.okeimind.shared.WormRetention;
import io.github.okeimind.shared.adapters.worm.VersionAppendingWorm;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * WORM vazia cuja listagem, a primeira chamada da conferência e do verificador, espera o teste ou
 * falha.
 */
final class HoldingWorm implements WormPort {

  private final VersionAppendingWorm delegate = new VersionAppendingWorm();

  /** Quanto a listagem interrompida demora a voltar, mais que o fechamento do banco. */
  private static final Duration SLOW_INTERRUPTION = Duration.ofSeconds(1);

  private final CountDownLatch released;
  private volatile boolean failing;

  private HoldingWorm(CountDownLatch released) {
    this.released = released;
  }

  static HoldingWorm open() {
    return new HoldingWorm(new CountDownLatch(0));
  }

  /** Toda listagem espera {@link #release}. */
  static HoldingWorm held() {
    return new HoldingWorm(new CountDownLatch(1));
  }

  static HoldingWorm failing() {
    HoldingWorm worm = open();
    worm.failing = true;
    return worm;
  }

  /** A WORM volta: a listagem deixa de falhar. */
  void recover() {
    failing = false;
  }

  void release() {
    released.countDown();
  }

  private static void pause(Duration time) {
    long end = System.nanoTime() + time.toNanos();
    while (System.nanoTime() < end) {
      LockSupport.parkNanos(end - System.nanoTime());
    }
  }

  @Override
  public List<String> list(String prefix) {
    try {
      if (!released.await(2, TimeUnit.MINUTES)) {
        throw new WormException("WORM listing was never released");
      }
    } catch (InterruptedException e) {
      pause(SLOW_INTERRUPTION);
      Thread.currentThread().interrupt();
      throw new WormException("WORM listing interrupted");
    }
    if (failing) {
      throw new WormException("WORM listing failed");
    }
    return delegate.list(prefix);
  }

  @Override
  public String putIfAbsent(String key, byte[] content) {
    return delegate.putIfAbsent(key, content);
  }

  @Override
  public Optional<byte[]> read(String key, String versionId) {
    return delegate.read(key, versionId);
  }

  @Override
  public List<String> versions(String key) {
    return delegate.versions(key);
  }

  @Override
  public Optional<WormRetention> retention(String key, String versionId) {
    return delegate.retention(key, versionId);
  }

  @Override
  public WormBucketLock bucketLock(WormEnvironment environment) {
    return delegate.bucketLock(environment);
  }
}
