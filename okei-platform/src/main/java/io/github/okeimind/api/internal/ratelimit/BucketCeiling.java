package io.github.okeimind.api.internal.ratelimit;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Teto de linhas de uma classe de balde cuja chave quem chama escolhe. A chave que já tem linha
 * passa sempre; a nova só passa com menos linhas do que o teto. No teto, as linhas vencidas, que
 * valem um balde cheio, saem antes de a nova ser recusada, em lotes de {@value #DELETE_BATCH}.
 *
 * <p>Contar a classe a cada chave nova faria do teto um custo que o atacante paga barato. A conta
 * vem do banco no máximo uma vez a cada {@link #RECOUNT}, e entre duas contagens cada linha que
 * esta instância cria soma uma. As linhas que outra instância criou depois da contagem só aparecem
 * na seguinte, e também as desta instância que ainda estavam em voo na hora da contagem.
 */
public final class BucketCeiling implements BucketAdmission {

  /** Validade de uma contagem. */
  static final Duration RECOUNT = Duration.ofSeconds(1);

  /** Linhas vencidas apagadas de cada vez. */
  static final int DELETE_BATCH = 1_000;

  private final BucketTable table;
  private final int maxBuckets;
  private final Clock clock;

  private @Nullable Instant countedAt;
  private int rows;

  public BucketCeiling(BucketTable table, int maxBuckets, Clock clock) {
    if (maxBuckets < 1) {
      throw new IllegalArgumentException("rate limit bucket ceiling must be at least 1");
    }
    this.table = Objects.requireNonNull(table, "table");
    this.maxBuckets = maxBuckets;
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  @Override
  public boolean admits(byte[] key) {
    return table.contains(key) || reserve();
  }

  /**
   * Reserva o lugar de uma linha nova, para quem já sabe que a chave não tem linha; {@code false}
   * no teto.
   */
  public synchronized boolean reserve() {
    Instant now = clock.instant();
    Instant last = countedAt;
    if (last == null || !now.isBefore(last.plus(RECOUNT))) {
      // Se a contagem falhar, o teto vale como cheio até a próxima.
      countedAt = now;
      rows = maxBuckets;
      int counted = table.countUpTo(maxBuckets);
      if (counted >= maxBuckets) {
        counted -= table.deleteExpired(now, DELETE_BATCH);
      }
      rows = counted;
    }
    if (rows >= maxBuckets) {
      return false;
    }
    rows++;
    return true;
  }
}
