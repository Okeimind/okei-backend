package io.github.okeimind.api.internal.ratelimit;

import java.time.Instant;

/** Linhas de uma classe de balde na tabela, para o {@link BucketCeiling}. */
public interface BucketTable {

  /** Se a chave já tem linha. */
  boolean contains(byte[] key);

  /** Quantas linhas a classe tem, contadas até {@code limit}. */
  int countUpTo(int limit);

  /** Apaga até {@code limit} linhas da classe vencidas em {@code now} e diz quantas apagou. */
  int deleteExpired(Instant now, int limit);
}
