package io.github.okeimind.shared;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.Objects;
import java.util.UUID;
import java.util.random.RandomGenerator;

/**
 * Gera identificadores UUID versão 7 (RFC 9562) a partir do {@link Clock} injetado.
 *
 * <p>Layout: 48 bits com os milissegundos desde a época Unix, 4 bits de versão, um contador de 42
 * bits (os 12 bits de {@code rand_a} e os 30 bits mais altos de {@code rand_b}), 2 bits de variante
 * e 32 bits aleatórios. É o método 1 da seção 6.2 da RFC 9562.
 *
 * <p>A cada milissegundo novo o contador recomeça num valor aleatório com o bit mais alto zerado;
 * dentro do mesmo milissegundo ele sobe de um em um. Se o relógio voltar, o gerador continua no
 * último milissegundo usado e só incrementa o contador. Se o contador esgotar, o milissegundo
 * avança um. Assim, os ids de uma instância saem em ordem estrita, tanto pela ordem do texto quanto
 * por {@link UUID#compareTo}.
 *
 * <p>Seguro para uso por vários threads.
 */
public final class UuidV7Generator {

  private static final long MAX_TIMESTAMP = (1L << 48) - 1;
  private static final int COUNTER_BITS = 42;
  private static final long MAX_COUNTER = (1L << COUNTER_BITS) - 1;
  private static final long COUNTER_SEED_MASK = (1L << (COUNTER_BITS - 1)) - 1;
  private static final int COUNTER_LOW_BITS = 30;
  private static final long COUNTER_LOW_MASK = (1L << COUNTER_LOW_BITS) - 1;
  private static final long VERSION_7 = 0x7L << 12;
  private static final long VARIANT_RFC = 0b10L << 62;

  private final Clock clock;
  private final RandomGenerator random;

  private long lastMillis = -1;
  private long counter;

  public UuidV7Generator(Clock clock) {
    this(clock, new SecureRandom());
  }

  UuidV7Generator(Clock clock, RandomGenerator random) {
    this.clock = Objects.requireNonNull(clock, "clock");
    this.random = Objects.requireNonNull(random, "random");
  }

  /** Devolve o próximo id, maior que todos os gerados antes por esta instância. */
  public UUID next() {
    long millis;
    long sequence;
    long randomBits;
    synchronized (this) {
      long now = clock.millis();
      if (now > lastMillis) {
        lastMillis = now;
        counter = random.nextLong() & COUNTER_SEED_MASK;
      } else if (counter < MAX_COUNTER) {
        counter++;
      } else {
        lastMillis++;
        counter = random.nextLong() & COUNTER_SEED_MASK;
      }
      if (lastMillis < 0 || lastMillis > MAX_TIMESTAMP) {
        throw new IllegalStateException("Clock is outside the UUIDv7 timestamp range");
      }
      millis = lastMillis;
      sequence = counter;
      randomBits = random.nextInt() & 0xFFFF_FFFFL;
    }
    long mostSignificant = millis << 16 | VERSION_7 | sequence >>> COUNTER_LOW_BITS;
    long leastSignificant = VARIANT_RFC | (sequence & COUNTER_LOW_MASK) << 32 | randomBits;
    return new UUID(mostSignificant, leastSignificant);
  }

  /** Só para teste: posiciona o estado interno para exercitar o esgotamento do contador. */
  synchronized void startAt(long millis, long counter) {
    this.lastMillis = millis;
    this.counter = counter;
  }
}
