package archfixtures.tenanttx.envelopes;

import org.springframework.transaction.support.TransactionTemplate;

/** Cumpre a regra: serviço que não é repositório de tenant pode usar o TransactionTemplate. */
public class EnvelopeService {

  private final TransactionTemplate transactions;

  public EnvelopeService(TransactionTemplate transactions) {
    this.transactions = transactions;
  }

  public void run() {
    transactions.executeWithoutResult(status -> {});
  }
}
