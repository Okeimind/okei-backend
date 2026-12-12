package archfixtures.tenanttx.envelopes.internal;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionDefinition;

/** Ajudante que abre transação pelo gerenciador; não é repositório de tenant. */
public class EnvelopeTransactions {

  private final PlatformTransactionManager transactionManager;

  public EnvelopeTransactions(PlatformTransactionManager transactionManager) {
    this.transactionManager = transactionManager;
  }

  public void begin() {
    transactionManager.commit(
        transactionManager.getTransaction(new DefaultTransactionDefinition()));
  }
}
