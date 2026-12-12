package archfixtures.tenanttx.envelopes.internal;

import io.github.okeimind.tenancy.TenantScoped;

/** Isca: repositório de tenant que abre a transação por um ajudante do mesmo módulo. */
public class HelperTransactionEnvelopeRepository implements TenantScoped {

  private final EnvelopeTransactions transactions;

  public HelperTransactionEnvelopeRepository(EnvelopeTransactions transactions) {
    this.transactions = transactions;
  }

  public void touch() {
    transactions.begin();
  }
}
