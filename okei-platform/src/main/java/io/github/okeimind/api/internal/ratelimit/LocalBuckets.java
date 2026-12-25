package io.github.okeimind.api.internal.ratelimit;

import io.github.bucket4j.TimeMeter;
import java.time.Duration;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;

/**
 * Baldes locais da instância, para quando o balde global não decide: na disputa da linha, com o
 * armazenamento fora do ar ou lento e sem vaga no executor. Cada balde usa a mesma política e o
 * mesmo relógio do balde global. Ele nasce com o último saldo que a instância viu dessa chave no
 * balde global ({@link #recordSeen}), ou cheio se ela não viu nenhum, e fica em memória até encher
 * de novo. O mapa tem teto de chaves: sem lugar para uma chave nova, {@link Decision.Full}, e quem
 * chama decide entre seguir sem limite e gastar do balde de transbordo ({@link #decideOverflow}).
 *
 * <p>Quem precisa de outro balde também aprovar reserva a ficha ({@link #reserve}) e a gasta ou
 * devolve depois. A ficha reservada não aprova mais ninguém, e a devolvida volta inteira.
 *
 * <p>As fichas gastas no balde local não chegam ao banco. Por isso o saldo visto depois delas não
 * substitui o local: o balde local fica com o saldo visto menos o que foi gasto só aqui e que o
 * tempo ainda não repôs. O saldo pode ficar negativo, até uma capacidade, quando o banco aprova
 * fichas que o local já tinha dado.
 *
 * <p>O saldo é guardado como o instante em que o balde estaria vazio, com reposição contínua de uma
 * ficha a cada {@code 60 s / perMinute}, sem frações acumuladas. Esse instante só anda para a
 * frente, e com ele o instante em que o balde enche. A fila de vencimentos usa isso: a chave é
 * conferida no vencimento que tinha ao entrar e, se gastou depois, volta à fila com o novo.
 */
public final class LocalBuckets {

  private static final long NANOS_PER_MINUTE = Duration.ofMinutes(1).toNanos();

  private final int maxKeys;
  private final TimeMeter clock;
  private final ConcurrentHashMap<Key, Entry> entries = new ConcurrentHashMap<>();

  /** O balde de transbordo: fora do mapa e do teto, e nunca removido. */
  private @Nullable Entry overflow;

  /** Vencimentos das chaves do mapa; também é a trava de quem põe e tira chave. */
  private final PriorityQueue<Due> dues = new PriorityQueue<>(Comparator.comparingLong(Due::at));

  public LocalBuckets(int maxKeys, TimeMeter clock) {
    if (maxKeys < 1) {
      throw new IllegalArgumentException("local rate limit buckets need room for one key");
    }
    this.maxKeys = maxKeys;
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /**
   * Guarda o saldo visto no balde global, descontado do que foi gasto só no local. Sem lugar para a
   * chave, não guarda.
   */
  public void recordSeen(byte[] key, long capacity, long perMinute, long available, long atNanos) {
    Key ref = new Key(key);
    long perToken = NANOS_PER_MINUTE / perMinute;
    long seenZeroAt = atNanos - Math.min(capacity, Math.max(0, available)) * perToken;
    while (true) {
      Entry entry = entryFor(ref, capacity, perToken, seenZeroAt, clock.currentTimeNanos());
      if (entry == null) {
        return;
      }
      synchronized (entry) {
        if (!entry.removed) {
          entry.see(seenZeroAt, atNanos);
          return;
        }
      }
    }
  }

  /** Consome uma ficha do balde local da chave. */
  public Decision decide(byte[] key, long capacity, long perMinute) {
    long now = clock.currentTimeNanos();
    Key ref = new Key(key);
    long perToken = NANOS_PER_MINUTE / perMinute;
    while (true) {
      Entry entry = entryFor(ref, capacity, perToken, now - capacity * perToken, now);
      if (entry == null) {
        return new Decision.Full();
      }
      synchronized (entry) {
        if (!entry.removed) {
          return entry.consume(now);
        }
      }
    }
  }

  /**
   * Reserva uma ficha do balde da chave. Quem recebe {@link Held} tem de gastá-la ou devolvê-la.
   */
  public Attempt reserve(byte[] key, long capacity, long perMinute) {
    long now = clock.currentTimeNanos();
    Key ref = new Key(key);
    long perToken = NANOS_PER_MINUTE / perMinute;
    while (true) {
      Entry entry = entryFor(ref, capacity, perToken, now - capacity * perToken, now);
      if (entry == null) {
        return new NoPlace();
      }
      synchronized (entry) {
        if (!entry.removed) {
          long wait = entry.waitFor(now);
          if (wait > 0) {
            return new Refused(wait);
          }
          entry.held++;
          return new Held(entry, clock);
        }
      }
    }
  }

  /**
   * Espera da próxima ficha pelo que o mapa sabe da chave, sem consumir; zero se há ficha. É no
   * máximo o tempo de uma ficha: o saldo negativo é do que foi gasto só aqui, e o balde global, que
   * não o conhece, não espera por ele. Quem gasta deste balde ({@link #decide}, {@link #reserve})
   * recebe a espera inteira.
   */
  public long knownWait(byte[] key) {
    Entry entry = entries.get(new Key(key));
    if (entry == null) {
      return 0;
    }
    synchronized (entry) {
      return Math.min(entry.perToken, entry.waitFor(clock.currentTimeNanos()));
    }
  }

  /**
   * Consome uma ficha do balde de transbordo, um só para todas as chaves sem lugar no mapa. Ele
   * nasce cheio na primeira vez.
   */
  public synchronized Decision decideOverflow(long capacity, long perMinute) {
    long now = clock.currentTimeNanos();
    long perToken = NANOS_PER_MINUTE / perMinute;
    Entry shared = overflow;
    if (shared == null) {
      shared = new Entry(capacity, perToken, now - capacity * perToken);
      overflow = shared;
    }
    return shared.consume(now);
  }

  /** Chaves guardadas agora. */
  public int size() {
    return entries.size();
  }

  /**
   * O balde da chave, criado com o vazio em {@code zeroAt} se ela não tem um; {@code null} sem
   * lugar. As chaves que já encheram saem antes de a nova entrar.
   */
  private @Nullable Entry entryFor(Key ref, long capacity, long perToken, long zeroAt, long now) {
    Entry known = entries.get(ref);
    if (known != null) {
      return known;
    }
    synchronized (dues) {
      known = entries.get(ref);
      if (known != null) {
        return known;
      }
      removeRefilled(now);
      if (entries.size() >= maxKeys) {
        return null;
      }
      Entry created = new Entry(capacity, perToken, zeroAt);
      entries.put(ref, created);
      dues.add(new Due(created.fullAt(), ref, created));
      return created;
    }
  }

  private void removeRefilled(long now) {
    Due due = dues.peek();
    while (due != null && due.at <= now) {
      dues.poll();
      Entry entry = due.entry;
      synchronized (entry) {
        if (entry.held == 0 && entry.fullAt() <= now) {
          entry.removed = true;
          entries.remove(due.key);
        } else {
          // Com ficha reservada o balde cheio fica: gastá-la fora do mapa seria não contá-la.
          dues.add(new Due(Math.max(entry.fullAt(), now + 1), due.key, entry));
        }
      }
      due = dues.peek();
    }
  }

  /** Resultado do balde local. */
  public sealed interface Decision {

    /** Ficha consumida. */
    record Approved(long remaining, long nanosToNextToken) implements Decision {}

    /** Sem ficha: espera até a próxima. */
    record Rejected(long nanosToNextToken) implements Decision {}

    /** Sem lugar para a chave no mapa. */
    record Full() implements Decision {}
  }

  /** Resultado de uma reserva. */
  public sealed interface Attempt {}

  /** Sem ficha livre: espera até a próxima. */
  public record Refused(long nanosToNextToken) implements Attempt {}

  /** Sem lugar para a chave no mapa. */
  public record NoPlace() implements Attempt {}

  /** Uma ficha reservada, que a primeira chamada gasta ou devolve. */
  public static final class Held implements Attempt {
    private final Entry entry;
    private final TimeMeter clock;
    private Decision.@Nullable Approved spent;
    private boolean released;

    private Held(Entry entry, TimeMeter clock) {
      this.entry = entry;
      this.clock = clock;
    }

    /** Gasta a ficha; repetida, só devolve o mesmo resultado. */
    public Decision.Approved spend() {
      synchronized (entry) {
        Decision.Approved result = spent;
        if (result == null) {
          if (released) {
            throw new IllegalStateException("rate limit token already released");
          }
          entry.held--;
          result = entry.spend(clock.currentTimeNanos());
          spent = result;
        }
        return result;
      }
    }

    /** Devolve a ficha; não faz nada se ela já foi gasta ou devolvida. */
    public void release() {
      synchronized (entry) {
        if (spent == null && !released) {
          released = true;
          entry.held--;
        }
      }
    }
  }

  /** Vencimento de uma chave: o instante em que o balde enchia quando ela entrou na fila. */
  private record Due(long at, Key key, Entry entry) {}

  /** Um balde; os campos mudam sob a trava do próprio objeto. */
  private static final class Entry {
    final long capacity;
    final long perToken;

    /** Instante em que o balde estaria vazio; depois de agora, o saldo é negativo. */
    long zeroAt;

    /** O mesmo instante no balde global, pelo último saldo visto. */
    long seenZeroAt;

    /** Fichas reservadas e ainda não gastas. */
    int held;

    /** A chave saiu do mapa: quem ainda tem este objeto procura o balde de novo. */
    boolean removed;

    Entry(long capacity, long perToken, long zeroAt) {
      this.capacity = capacity;
      this.perToken = perToken;
      this.zeroAt = zeroAt;
      this.seenZeroAt = zeroAt;
    }

    long fullAt() {
      return zeroAt + capacity * perToken;
    }

    /**
     * O saldo visto no global, com a diferença entre os dois baldes mantida. Ela diminui no tempo
     * em que o global ficou cheio, sem ter o que repor. Um saldo maior do que o tempo explica é de
     * um comando anterior, gravado com atraso, e não muda nada.
     */
    void see(long globalZeroAt, long at) {
      if (globalZeroAt < seenZeroAt) {
        return;
      }
      long globalBefore = Math.max(seenZeroAt, at - capacity * perToken);
      long spentOnlyHere = Math.max(0, zeroAt - globalBefore);
      zeroAt = globalZeroAt + spentOnlyHere;
      seenZeroAt = globalZeroAt;
    }

    /** Espera até haver uma ficha que ninguém reservou; zero se já há. */
    long waitFor(long now) {
      long empty = Math.max(zeroAt, now - capacity * perToken);
      return Math.max(0, empty + (held + 1) * perToken - now);
    }

    /** Gasta uma ficha; o que passou da capacidade se perde antes. */
    Decision.Approved spend(long now) {
      zeroAt = Math.max(zeroAt, now - capacity * perToken) + perToken;
      long elapsed = now - zeroAt - held * perToken;
      long remaining = Math.max(0, elapsed / perToken);
      return new Decision.Approved(remaining, remaining > 0 ? 0 : perToken - elapsed);
    }

    Decision consume(long now) {
      long wait = waitFor(now);
      return wait > 0 ? new Decision.Rejected(wait) : spend(now);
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
