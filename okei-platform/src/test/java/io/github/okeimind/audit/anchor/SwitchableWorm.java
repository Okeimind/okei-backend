package io.github.okeimind.audit.anchor;

import io.github.okeimind.shared.WormException;
import io.github.okeimind.shared.WormPort;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/**
 * WORM dos testes que delega a outra e pode falhar na leitura ou na escrita, ou só na leitura do
 * objeto ou na retenção de uma chave, ou segurar a escrita até o teste liberar.
 */
final class SwitchableWorm implements WormPort {

  private final WormPort delegate;
  volatile boolean failReads;
  volatile boolean failWrites;

  /** A escrita responde como gravada e não grava nada: a linha vai ao banco sem o objeto. */
  volatile boolean dropWrites;

  /** Chave cujo objeto não se lê; a listagem e as consultas dela respondem. */
  volatile @Nullable String failObjectReadOf;

  private volatile @Nullable String failRetentionOf;
  private volatile int retentionAnswersLeft;

  private volatile CountDownLatch holdWrites = new CountDownLatch(0);
  private volatile CountDownLatch writeArrived = new CountDownLatch(0);

  SwitchableWorm(WormPort delegate) {
    this.delegate = delegate;
  }

  /** A consulta de retenção da chave responde {@code answers} vezes e depois falha. */
  void failRetentionOf(String key, int answers) {
    retentionAnswersLeft = answers;
    failRetentionOf = key;
  }

  /** A leitura do objeto e a consulta de retenção voltam a responder para toda chave. */
  void healKeys() {
    failObjectReadOf = null;
    failRetentionOf = null;
  }

  /** A próxima escrita espera {@link #release()}. */
  void holdNextWrite() {
    holdWrites = new CountDownLatch(1);
    writeArrived = new CountDownLatch(1);
  }

  boolean awaitWrite() throws InterruptedException {
    return writeArrived.await(30, TimeUnit.SECONDS);
  }

  void release() {
    holdWrites.countDown();
  }

  @Override
  public String putIfAbsent(String key, byte[] content) {
    writeArrived.countDown();
    try {
      holdWrites.await(60, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    if (failWrites) {
      throw new WormException("WORM write refused");
    }
    if (dropWrites) {
      return "1";
    }
    return delegate.putIfAbsent(key, content);
  }

  @Override
  public Optional<byte[]> read(String key, String versionId) {
    if (failReads || key.equals(failObjectReadOf)) {
      throw new WormException("WORM read failed");
    }
    return delegate.read(key, versionId);
  }

  @Override
  public List<String> list(String prefix) {
    if (failReads) {
      throw new WormException("WORM listing failed");
    }
    return delegate.list(prefix);
  }

  @Override
  public List<String> versions(String key) {
    if (failReads) {
      throw new WormException("WORM versions failed");
    }
    return delegate.versions(key);
  }

  @Override
  public Optional<io.github.okeimind.shared.WormRetention> retention(String key, String versionId) {
    if (failReads || key.equals(failRetentionOf) && retentionAnswersLeft-- <= 0) {
      throw new WormException("WORM retention failed");
    }
    return delegate.retention(key, versionId);
  }

  @Override
  public io.github.okeimind.shared.WormBucketLock bucketLock(
      io.github.okeimind.shared.WormEnvironment environment) {
    return delegate.bucketLock(environment);
  }
}
