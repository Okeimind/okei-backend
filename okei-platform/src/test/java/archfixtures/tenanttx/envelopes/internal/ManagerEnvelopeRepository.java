package archfixtures.tenanttx.envelopes.internal;

import io.github.okeimind.tenancy.TenantScoped;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

/** Isca: repositório de tenant que abre a própria transação pelo gerenciador. */
public class ManagerEnvelopeRepository implements TenantScoped {

  private final PlatformTransactionManager transactionManager;

  public ManagerEnvelopeRepository(PlatformTransactionManager transactionManager) {
    this.transactionManager = transactionManager;
  }

  public void touch() {
    TransactionStatus status =
        transactionManager.getTransaction(new DefaultTransactionDefinition());
    transactionManager.commit(status);
  }
}
