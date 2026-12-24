package io.github.okeimind.api.internal.ratelimit;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Teto de linhas que esta instância cria por minuto numa classe de balde por endereço. Quem tem uma
 * faixa grande de IPv6 troca de rede a cada requisição, e sem teto a tabela cresceria no ritmo
 * dele. A chave que já tem linha passa sempre; a nova só passa com menos criações do que o teto nos
 * últimos 60 segundos, contados para trás a partir de cada requisição.
 *
 * <p>A conta fica na memória da instância, sem contador no banco: uma linha que toda chave nova
 * atualizasse seria um ponto de disputa que o atacante escolhe. A chave aceita conta mesmo que o
 * consumo dela falhe em seguida.
 */
public final class BucketCreationRate implements BucketAdmission {

  /** Janela da conta. */
  static final Duration WINDOW = Duration.ofMinutes(1);

  private final Predicate<byte[]> known;
  private final int maxPerMinute;
  private final Clock clock;

  /** Instantes das criações da janela, do mais antigo ao mais novo, no máximo o teto. */
  private final ArrayDeque<Instant> created = new ArrayDeque<>();

  /**
   * @param known se a chave já tem linha na tabela
   * @param maxPerMinute linhas novas por minuto, no mínimo 1
   */
  public BucketCreationRate(Predicate<byte[]> known, int maxPerMinute, Clock clock) {
    if (maxPerMinute < 1) {
      throw new IllegalArgumentException("rate limit new buckets per minute must be at least 1");
    }
    this.known = Objects.requireNonNull(known, "known");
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
    if (created.size() >= maxPerMinute) {
      return false;
    }
    created.addLast(now);
    return true;
  }
}
