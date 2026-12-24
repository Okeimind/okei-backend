package io.github.okeimind.shared;

/**
 * Erro de programação: a porta foi chamada com uma transação do banco ativa na thread. A chamada à
 * TSA nunca acontece dentro de uma transação, para a espera pela TSA não prender a conexão do
 * banco. Quem chama roda fora de transação; no tratador de job, a chamada fica na segunda fase do
 * {@code PhasedJobHandler}.
 */
public final class TimestampCalledInTransactionException extends TimestampException {

  private static final long serialVersionUID = 1L;

  public static final String REASON = "called_in_transaction";

  public TimestampCalledInTransactionException(TimestampEnvironment environment) {
    super(environment, REASON, "TSA called inside a database transaction");
  }

  @Override
  public boolean retryable() {
    return false;
  }
}
