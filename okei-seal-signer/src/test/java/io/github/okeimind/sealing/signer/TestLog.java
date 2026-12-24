package io.github.okeimind.sealing.signer;

import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/** Registro em memória que recusa a segunda escrita e pode falhar ou travar. */
final class TestLog implements SignatureLogPort {

  final Map<String, byte[]> objects = new ConcurrentSkipListMap<>();
  final AtomicInteger interrupted = new AtomicInteger();
  volatile boolean failing;
  volatile CountDownLatch hangUntil;
  volatile Runnable onWrite = () -> {};

  @Override
  public void putNew(String key, byte[] content) {
    if (failing) {
      throw new SignatureLogException();
    }
    CountDownLatch latch = hangUntil;
    if (latch != null) {
      try {
        latch.await();
      } catch (InterruptedException e) {
        interrupted.incrementAndGet();
        throw new SignatureLogException();
      }
    }
    if (objects.putIfAbsent(key, content.clone()) != null) {
      throw new SignatureLogException();
    }
    onWrite.run();
  }
}
