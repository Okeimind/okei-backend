package io.github.okeimind.api.internal.ratelimit;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Teto de linhas que esta instância cria por minuto numa classe de balde cuja chave quem chama
 * escolhe: o endereço, que uma faixa grande de IPv6 troca a cada requisição, e o {@code key_id}
 * apresentado. Sem teto, a tabela cresceria no ritmo de quem chama. A chave que já tem linha passa
 * sempre; a nova só passa com menos criações do que o teto nos últimos 60 segundos, contados para
 * trás a partir de cada requisição.
 *
 * <p>A conta fica na memória da instância, sem contador no banco: uma linha que toda chave nova
 * atualizasse seria um ponto de disputa que o atacante escolhe. A chave aceita conta mesmo que o
 * consumo dela falhe em seguida.
 *
 * <p>A classe que também tem teto de linhas na tabela o entrega em {@code room}, consultado só
 * quando ainda há lugar no minuto. A chave que ele recusa não ocupa lugar aqui, e a recusada aqui
 * não é somada lá.
 */
public final class NewKeyRateCeiling implements BucketAdmission {

  /** Janela da conta. */
  static final Duration WINDOW = Duration.ofMinutes(1);

  private final Predicate<byte[]> known;
  private final BooleanSupplier room;
  private final int maxPerMinute;
  private final Clock clock;

  /** Instantes das criações da janela, do mais antigo ao mais novo, no máximo o teto. */
  private final ArrayDeque<Instant> created = new ArrayDeque<>();

  /**
   * @param known se a chave já tem linha na tabela
   * @param maxPerMinute linhas novas por minuto, no mínimo 1
   */
  public NewKeyRateCeiling(Predicate<byte[]> known, int maxPerMinute, Clock clock) {
    this(known, maxPerMinute, clock, () -> true);
  }

  /**
   * @param known se a chave já tem linha na tabela
   * @param maxPerMinute linhas novas por minuto, no mínimo 1
   * @param room reserva o lugar da linha nova na tabela; {@code false} quando não há
   */
  public NewKeyRateCeiling(
      Predicate<byte[]> known, int maxPerMinute, Clock clock, BooleanSupplier room) {
    if (maxPerMinute < 1) {
      throw new IllegalArgumentException("rate limit new buckets per minute must be at least 1");
    }
    this.known = Objects.requireNonNull(known, "known");
    this.room = Objects.requireNonNull(room, "room");
    this.maxPerMinute = maxPerMinute;
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  @Override
  public boolean admits(byte[] key) {
    return known.test(key) || reserve();
  }

  private synchronized boolean reserve() {
    Instant now = clock.instant();
    Instant windowStart = now.minus(WINDOW);
    while (!created.isEmpty() && !created.getFirst().isAfter(windowStart)) {
      created.removeFirst();
    }
    if (created.size() >= maxPerMinute || !room.getAsBoolean()) {
      return false;
    }
    created.addLast(now);
    return true;
  }
}
