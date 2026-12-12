package archfixtures.tenanttx.envelopes.internal;

import io.github.okeimind.tenancy.TenantScoped;
import org.springframework.transaction.support.TransactionTemplate;

/** Isca: repositório de tenant que abre a transação por uma classe aninhada. */
public class NestedTransactionEnvelopeRepository implements TenantScoped {

  private final Transactions transactions;

  public NestedTransactionEnvelopeRepository(TransactionTemplate template) {
    this.transactions = new Transactions(template);
  }

  public void touch() {
    transactions.run();
  }

  static final class Transactions {

    private final TransactionTemplate template;

    Transactions(TransactionTemplate template) {
      this.template = template;
    }

    void run() {
      template.executeWithoutResult(status -> {});
    }
  }
}
