package io.github.okeimind.ops.internal.jobs;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.UUID;
import java.util.random.RandomGenerator;

/**
 * Gera o id do job no formato UUIDv7: 48 bits de milissegundos do relógio, versão 7, variante RFC
 * 9562 e o resto aleatório. Fica aqui até o gerador de ids do módulo shared existir.
 */
public final class JobIds {

  private final Clock clock;
  private final RandomGenerator random;

  public JobIds(Clock clock) {
    this(clock, new SecureRandom());
  }

  JobIds(Clock clock, RandomGenerator random) {
    this.clock = clock;
    this.random = random;
  }

  public UUID next() {
    long millis = clock.millis();
    long mostSignificant = (millis << 16) | 0x7000L | (random.nextLong() & 0x0FFFL);
    long leastSignificant = (random.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
    return new UUID(mostSignificant, leastSignificant);
  }
}
