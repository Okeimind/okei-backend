package io.github.okeimind.idempotency;

import io.github.okeimind.idempotency.internal.LockKeyDerivation;
import io.github.okeimind.idempotency.internal.RecordKey;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Derivação da trava trocável no teste: a de produção, uma que faz todas as chaves colidirem na
 * mesma trava, ou uma que dá trava nova a cada chamada, que é o caminho sem trava.
 */
public final class SwitchableLockKeys implements LockKeyDerivation {

  /** Modo da derivação. */
  public enum Mode {
    PRODUCTION,
    COLLIDING,
    NO_LOCK
  }

  /** Chave da trava de todas as chaves no modo {@link Mode#COLLIDING}. */
  public static final long COLLIDING_KEY = 4_242_424_242L;

  private final LockKeyDerivation production;
  private volatile Mode mode = Mode.PRODUCTION;

  public SwitchableLockKeys(LockKeyDerivation production) {
    this.production = production;
  }

  public void use(Mode mode) {
    this.mode = mode;
  }

  @Override
  public long derive(RecordKey key) {
    return switch (mode) {
      case PRODUCTION -> production.derive(key);
      case COLLIDING -> COLLIDING_KEY;
      case NO_LOCK -> ThreadLocalRandom.current().nextLong();
    };
  }
}
