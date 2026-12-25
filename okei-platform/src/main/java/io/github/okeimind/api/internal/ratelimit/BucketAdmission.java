package io.github.okeimind.api.internal.ratelimit;

/**
 * Diz, dentro do comando em voo da chave, se o balde dela pode existir na tabela. Recusada, a chave
 * sai em {@link StoreResult.NoRoom} sem consumir ficha e sem criar linha.
 */
@FunctionalInterface
public interface BucketAdmission {

  /** Toda chave pode ter o seu balde. */
  BucketAdmission ANY = key -> true;

  boolean admits(byte[] key);
}
