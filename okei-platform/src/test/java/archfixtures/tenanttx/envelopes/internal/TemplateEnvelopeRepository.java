package archfixtures.tenanttx.envelopes.internal;

import io.github.okeimind.tenancy.TenantScoped;
import org.springframework.transaction.support.TransactionTemplate;

/** Isca: repositório de tenant que abre a própria transação por TransactionTemplate. */
public class TemplateEnvelopeRepository implements TenantScoped {

  private final TransactionTemplate transactions;

  public TemplateEnvelopeRepository(TransactionTemplate transactions) {
    this.transactions = transactions;
  }

  public void touch() {
    transactions.executeWithoutResult(status -> {});
  }
}
