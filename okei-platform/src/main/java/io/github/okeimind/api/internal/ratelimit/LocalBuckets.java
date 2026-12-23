package io.github.okeimind.api.internal.ratelimit;

import io.github.bucket4j.TimeMeter;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Baldes locais da instância, para quando o balde global não decide: na disputa da linha, com o
 * armazenamento fora do ar ou lento e sem vaga no executor. Cada balde usa a mesma política e o
 * mesmo relógio do balde global. Ele nasce com o último saldo que a instância viu dessa chave no
 * balde global ({@link #recordSeen}), ou cheio se ela não viu nenhum, e fica em memória até encher
 * de novo. O mapa tem teto de chaves: sem lugar para uma chave nova, {@link Decision.Full}.
 *
 * <p>O saldo é guardado como o instante em que o balde estaria vazio, com reposição contínua de uma
 * ficha a cada {@code 60 s / perMinute}, sem frações acumuladas.
 */
public final class LocalBuckets {

  private static final long NANOS_PER_MINUTE = Duration.ofMinutes(1).toNanos();
  private static final long SWEEP_EVERY = Duration.ofSeconds(1).toNanos();

  private final int maxKeys;
  private final TimeMeter clock;
  private final ConcurrentHashMap<Key, Entry> entries = new ConcurrentHashMap<>();
  private volatile long lastSweep = Long.MIN_VALUE;

  public LocalBuckets(int maxKeys, TimeMeter clock) {
    if (maxKeys < 1) {
      throw new IllegalArgumentException("local rate limit buckets need room for one key");
    }
    this.maxKeys = maxKeys;
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** Guarda o saldo visto no balde global. Sem lugar para a chave, não guarda. */
  public void recordSeen(byte[] key, long capacity, long perMinute, long available, long atNanos) {
    Key ref = new Key(key);
    Entry entry = entries.get(ref);
    if (entry == null) {
      if (!roomFor(clock.currentTimeNanos())) {
        return;
      }
      entry = entries.computeIfAbsent(ref, any -> new Entry(capacity, perMinute));
    }
    synchronized (entry) {
      entry.zeroAt = atNanos - Math.min(capacity, Math.max(0, available)) * entry.perToken;
    }
  }

  /** Consome uma ficha do balde local da chave. */
  public Decision decide(byte[] key, long capacity, long perMinute) {
    long now = clock.currentTimeNanos();
    Key ref = new Key(key);
    Entry entry = entries.get(ref);
    if (entry == null) {
      if (!roomFor(now)) {
        return new Decision.Full();
      }
      entry = entries.computeIfAbsent(ref, any -> new Entry(capacity, perMinute).fullAt(now));
    }
    synchronized (entry) {
      return entry.consume(now);
    }
  }

  /** Chaves guardadas agora. */
  public int size() {
    return entries.size();
  }

  /** Há lugar para uma chave nova, depois de tirar as que já encheram (no máximo uma vez por s). */
  private boolean roomFor(long now) {
    if (entries.size() < maxKeys) {
      return true;
    }
    if (now - lastSweep >= SWEEP_EVERY) {
      lastSweep = now;
      entries.entrySet().removeIf(each -> each.getValue().isFull(now));
    }
    return entries.size() < maxKeys;
  }

  /** Resultado do balde local. */
  public sealed interface Decision {

    /** Ficha consumida. */
    record Approved(long remaining, long nanosToNextToken) implements Decision {}

    /** Sem ficha: espera até a próxima. */
    record Rejected(long nanosToNextToken) implements Decision {}

    /** Sem lugar para a chave: a requisição segue sem limite. */
    record Full() implements Decision {}
  }

  private static final class Entry {
    final long capacity;
    final long perToken;
    long zeroAt;

    Entry(long capacity, long perMinute) {
      this.capacity = capacity;
      this.perToken = NANOS_PER_MINUTE / perMinute;
    }

    Entry fullAt(long now) {
      zeroAt = now - capacity * perToken;
      return this;
    }

    boolean isFull(long now) {
      synchronized (this) {
        return now - zeroAt >= capacity * perToken;
      }
    }

    Decision consume(long now) {
      long full = capacity * perToken;
      if (now - zeroAt > full) {
        zeroAt = now - full;
      }
      if (now - zeroAt < perToken) {
        return new Decision.Rejected(zeroAt + perToken - now);
      }
      zeroAt += perToken;
      long elapsed = now - zeroAt;
      long remaining = elapsed / perToken;
      long next = remaining > 0 ? 0 : perToken - elapsed;
      return new Decision.Approved(remaining, next);
    }
  }

  private record Key(byte[] bytes) {
    @Override
    public boolean equals(Object other) {
      return other instanceof Key key && Arrays.equals(bytes, key.bytes);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
      return "Key[redacted]";
    }
  }
}
