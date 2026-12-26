package io.github.okeimind.ops.internal.jobs;

import io.github.okeimind.shared.DatabaseConnectionLoss;
import java.sql.SQLException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Diz se a falha de uma transação deixou o resultado do {@code COMMIT} desconhecido: ele foi
 * pedido, e a resposta do servidor não chegou. O job pode estar concluído ou não.
 *
 * <p>Uma instância acompanha uma transação. O erro que o próprio servidor devolveu ao {@code
 * COMMIT}, como a violação de uma restrição adiada, não é desconhecido: a transação foi desfeita.
 */
final class CommitWatch implements TransactionSynchronization {

  /** O próprio servidor diz que não sabe se o comando terminou. */
  private static final String COMPLETION_UNKNOWN = "40003";

  private boolean requested;
  private boolean confirmed;

  /** Começa a acompanhar a transação da thread. Chamado dentro dela, antes do trabalho. */
  void start() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.registerSynchronization(this);
    }
  }

  @Override
  public void beforeCommit(boolean readOnly) {
    requested = true;
  }

  @Override
  public void afterCommit() {
    confirmed = true;
  }

  boolean leftUnknownBy(Throwable failure) {
    if (!requested || confirmed) {
      return false;
    }
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql) {
        return DatabaseConnectionLoss.isLoss(sql.getSQLState())
            || COMPLETION_UNKNOWN.equals(sql.getSQLState());
      }
    }
    return false;
  }
}
