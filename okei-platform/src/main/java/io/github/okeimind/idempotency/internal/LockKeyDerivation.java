package io.github.okeimind.idempotency.internal;

/**
 * Chave da trava consultiva de transação ({@code pg_try_advisory_xact_lock}) de um {@link
 * RecordKey}. Duas chaves diferentes podem cair na mesma trava; a colisão só faz uma esperar a
 * outra, com 409, porque a consulta e o índice único usam o {@link RecordKey} inteiro.
 */
@FunctionalInterface
public interface LockKeyDerivation {

  long derive(RecordKey key);
}
