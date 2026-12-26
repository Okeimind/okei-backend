package io.github.okeimind.idempotency;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Travas de teste: a requisição que chega com o cabeçalho {@code X-Test-Hold} fica retida dentro da
 * transação do negócio até o teste soltá-la. Só a primeira requisição com o nome fica retida; as
 * outras passam direto. Nenhum tempo de espera decide o resultado.
 */
public final class TestHolds {

  /** Cabeçalho com o nome da trava. */
  public static final String HEADER = "X-Test-Hold";

  private static final Duration LIMIT = Duration.ofSeconds(30);

  private final Map<String, Hold> holds = new ConcurrentHashMap<>();

  /** Prepara a trava antes de a requisição sair. */
  public Hold arm(String name) {
    Hold hold = new Hold();
    holds.put(name, hold);
    return hold;
  }

  /** Chamado pelo controller dentro da transação. */
  public void reached(String name) {
    Hold hold = holds.get(name);
    if (hold != null && hold.taken.compareAndSet(false, true)) {
      hold.entered.countDown();
      try {
        if (!hold.release.await(LIMIT.toSeconds(), TimeUnit.SECONDS)) {
          throw new IllegalStateException("test hold was never released");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("test hold interrupted", e);
      }
    }
  }

  /** Uma trava: a requisição entrou, e o teste a solta. */
  public static final class Hold {

    private final AtomicBoolean taken = new AtomicBoolean();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    /** Espera a requisição chegar à trava, dentro da transação. */
    public void awaitEntered() throws InterruptedException {
      if (!entered.await(LIMIT.toSeconds(), TimeUnit.SECONDS)) {
        throw new IllegalStateException("the held request never reached the hold");
      }
    }

    public void release() {
      release.countDown();
    }
  }
}
