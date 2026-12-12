package io.github.okeimind.privacy.internal.keys;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Cache de material de chave em memória, com validade de 60 s contada da gravação pelo {@link
 * Clock} injetado. A leitura não renova a validade: com o relógio em {@code gravação + 60 s} ou
 * depois, a entrada já não vale.
 *
 * <p>O cache fica com o array recebido em {@link #put} e devolve cópias. O array guardado é zerado
 * quando a entrada vence (na leitura ou na varredura), quando é retirada ({@link #remove}), quando
 * outra gravação na mesma chave a substitui e no {@link #clear}. Zerar é higiene de melhor esforço:
 * a JVM pode ter copiado os bytes antes.
 *
 * <p>Concorrência: cada entrada tem a própria trava, e a cópia devolvida pela leitura e a zeragem
 * acontecem sob ela. Uma leitura que encontra a entrada já zerada (substituída, retirada ou vencida
 * por outra thread entre a busca no mapa e a cópia) devolve vazio, como se a entrada não existisse,
 * e quem chamou lê de novo da origem. Nenhuma leitura devolve bytes zerados nem meio zerados.
 *
 * <p>Retirada definitiva ({@link #retire}): quem lê da origem pega um {@link #ticket} antes e grava
 * com ele ({@link #put(Object, byte[], long)}). Depois de {@code retire}, uma gravação com tíquete
 * anterior é recusada e o valor zerado: a leitura que pegou a linha antes da destruição não põe a
 * chave de volta no cache. A marca dura {@link #RETIRED_MARK} e sai na varredura.
 */
public final class KeyCache<K> {

  public static final Duration TTL = Duration.ofSeconds(60);

  /** Quanto a marca da retirada definitiva dura, muito acima do tempo de uma leitura da origem. */
  public static final Duration RETIRED_MARK = Duration.ofMinutes(10);

  private final Clock clock;
  private final Map<K, Entry> entries = new ConcurrentHashMap<>();
  private final Map<K, Retired> retired = new ConcurrentHashMap<>();
  private final AtomicLong generation = new AtomicLong();

  /** Marca de uma retirada definitiva: a geração em que aconteceu e o instante. */
  private record Retired(long generation, Instant at) {}

  public KeyCache(Clock clock) {
    this.clock = clock;
  }

  /** Cópia do valor, se a entrada existe e ainda vale. Entrada vencida sai e é zerada. */
  public Optional<byte[]> get(K key) {
    Entry entry = entries.get(key);
    if (entry == null) {
      return Optional.empty();
    }
    if (entry.expired(clock.instant())) {
      if (entries.remove(key, entry)) {
        entry.zero();
      }
      return Optional.empty();
    }
    return entry.copy();
  }

  /** Guarda o array recebido, sem cópia. A entrada anterior da mesma chave é zerada. */
  public void put(K key, byte[] value) {
    Entry previous = entries.put(key, new Entry(value, clock.instant().plus(TTL)));
    if (previous != null && !previous.holds(value)) {
      previous.zero();
    }
  }

  /** Tíquete de leitura: pegue antes de ler da origem e grave com ele. */
  public long ticket() {
    return generation.get();
  }

  /**
   * Grava como {@link #put(Object, byte[])}, a não ser que a chave tenha sido retirada de vez
   * depois do tíquete: nesse caso o valor é zerado e nada entra.
   *
   * @return true quando gravou
   */
  public boolean put(K key, byte[] value, long ticket) {
    boolean[] stored = {false};
    entries.compute(
        key,
        (k, previous) -> {
          Retired mark = retired.get(k);
          if (mark != null && ticket < mark.generation()) {
            return previous;
          }
          if (previous != null && !previous.holds(value)) {
            previous.zero();
          }
          stored[0] = true;
          return new Entry(value, clock.instant().plus(TTL));
        });
    if (!stored[0]) {
      Arrays.fill(value, (byte) 0);
    }
    return stored[0];
  }

  /**
   * Retira de vez: tira e zera a entrada e recusa as gravações com tíquete anterior a esta chamada.
   */
  public void retire(K key) {
    entries.compute(
        key,
        (k, previous) -> {
          retired.put(k, new Retired(generation.incrementAndGet(), clock.instant()));
          if (previous != null) {
            previous.zero();
          }
          return null;
        });
  }

  /** Retira a entrada e zera o array guardado. */
  public void remove(K key) {
    Entry removed = entries.remove(key);
    if (removed != null) {
      removed.zero();
    }
  }

  /** Remove e zera as entradas vencidas e as marcas de retirada antigas. Devolve quantas saíram. */
  public int sweep() {
    Instant now = clock.instant();
    retired.values().removeIf(mark -> !now.isBefore(mark.at().plus(RETIRED_MARK)));
    int removed = 0;
    for (Iterator<Map.Entry<K, Entry>> it = entries.entrySet().iterator(); it.hasNext(); ) {
      Map.Entry<K, Entry> current = it.next();
      if (current.getValue().expired(now) && entries.remove(current.getKey(), current.getValue())) {
        current.getValue().zero();
        removed++;
      }
    }
    return removed;
  }

  /** Remove e zera todas as entradas. */
  public void clear() {
    for (K key : entries.keySet()) {
      remove(key);
    }
  }

  public int size() {
    return entries.size();
  }

  @Override
  public String toString() {
    return "KeyCache[" + entries.size() + " entries]";
  }

  /** Material guardado, com a cópia e a zeragem exclusivas sob a trava da própria entrada. */
  private static final class Entry {
    private final byte[] value;
    private final Instant expiresAt;
    private boolean zeroed;

    Entry(byte[] value, Instant expiresAt) {
      this.value = value;
      this.expiresAt = expiresAt;
    }

    boolean expired(Instant now) {
      return !now.isBefore(expiresAt);
    }

    boolean holds(byte[] other) {
      return value == other;
    }

    /** Cópia do valor, ou vazio se a entrada já foi zerada. */
    synchronized Optional<byte[]> copy() {
      return zeroed ? Optional.empty() : Optional.of(value.clone());
    }

    synchronized void zero() {
      Arrays.fill(value, (byte) 0);
      zeroed = true;
    }
  }
}
